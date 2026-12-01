package com.revesis.usbwire;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.usbwire.Native;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Generic USB bridge: lists every USB device attached to the phone (directly or
 * behind an OTG hub), lets the user pick one, opens it with the Android USB Host
 * API (no root), and runs the embedded usbwire QUIC server in-process over its
 * fd. A usbwire client on the LAN attaches the chosen device via vhci and the
 * remote kernel loads whatever driver matches it (cdc-acm, usbhid, usb-storage,
 * ...).
 */
public class MainActivity extends Activity {

    static final String LISTEN = "0.0.0.0:7443";
    static final String ACTION_PERM = "com.revesis.usbwire.USB_PERMISSION";

    private UsbManager usb;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView logView;
    private TextView header;
    private ScrollView scroll;
    private LinearLayout deviceList;
    private File stateDir;
    private volatile boolean started = false;
    private UsbDeviceConnection conn;   // must stay open while the server runs
    private String exportedKey = null;  // vid:pid of the device being exported
    private long logPos = 0;

    private final BroadcastReceiver permReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!ACTION_PERM.equals(i.getAction())) return;
            UsbDevice dev = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean granted = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (granted && dev != null) openAndStart(dev);
            else append("USB permission denied");
        }
    };

    // Refresh the on-screen device list when something is plugged/unplugged.
    private final BroadcastReceiver hotplugReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(a)
                    || UsbManager.ACTION_USB_DEVICE_DETACHED.equals(a)) {
                buildDeviceList();
            }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        usb = (UsbManager) getSystemService(USB_SERVICE);
        stateDir = new File(getFilesDir(), "usbwire");
        stateDir.mkdirs();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        header = new TextView(this);
        header.setText("USB Bridge  —  listening on " + LISTEN
                + "\nPick a device below to export it over usbwire.");
        root.addView(header);

        Button refresh = new Button(this);
        refresh.setText("Refresh device list");
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { buildDeviceList(); }
        });
        root.addView(refresh);

        deviceList = new LinearLayout(this);
        deviceList.setOrientation(LinearLayout.VERTICAL);
        root.addView(deviceList);

        scroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(11);
        logView.setTypeface(Typeface.MONOSPACE);
        scroll.addView(logView);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        IntentFilter pf = new IntentFilter(ACTION_PERM);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permReceiver, pf, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(permReceiver, pf);
        }
        IntentFilter hf = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        hf.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        registerReceiver(hotplugReceiver, hf);

        append("Ready. abi=" + Build.SUPPORTED_ABIS[0] + " sdk=" + Build.VERSION.SDK_INT);
        buildDeviceList();

        // Launched by USB_DEVICE_ATTACHED? That device is already permitted.
        UsbDevice attached = getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (attached != null) openAndStart(attached);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        UsbDevice attached = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (attached != null) openAndStart(attached);
    }

    /** Rebuild the tappable list of currently attached USB devices. */
    private void buildDeviceList() {
        deviceList.removeAllViews();
        java.util.Collection<UsbDevice> devs = usb.getDeviceList().values();
        if (devs.isEmpty()) {
            TextView t = new TextView(this);
            t.setText("No USB devices. Plug one in (via OTG / hub).");
            deviceList.addView(t);
            return;
        }
        for (final UsbDevice d : devs) {
            Button btn = new Button(this);
            btn.setAllCaps(false);
            btn.setText(describe(d));
            btn.setEnabled(!started);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { select(d); }
            });
            deviceList.addView(btn);
        }
    }

    private String describe(UsbDevice d) {
        String key = String.format("%04x:%04x", d.getVendorId(), d.getProductId());
        StringBuilder s = new StringBuilder(key);
        String name = null;
        if (Build.VERSION.SDK_INT >= 21) {
            name = d.getProductName();
            if (name == null) name = d.getManufacturerName();
        }
        if (name != null && !name.isEmpty()) s.append("  ").append(name);
        s.append("  [").append(classStr(d.getDeviceClass()));
        // Device class 0 = "per interface"; show the first interface's class.
        if (d.getDeviceClass() == 0 && d.getInterfaceCount() > 0) {
            s.append("/").append(classStr(d.getInterface(0).getInterfaceClass()));
        }
        s.append("]");
        if (key.equals(exportedKey)) s.append("  ← exporting");
        return s.toString();
    }

    private static String classStr(int cls) {
        switch (cls) {
            case UsbConstants.USB_CLASS_PER_INTERFACE: return "per-iface";
            case UsbConstants.USB_CLASS_AUDIO:         return "audio";
            case UsbConstants.USB_CLASS_COMM:          return "cdc";
            case UsbConstants.USB_CLASS_HID:           return "hid";
            case UsbConstants.USB_CLASS_PHYSICA:       return "phys";
            case UsbConstants.USB_CLASS_STILL_IMAGE:   return "image";
            case UsbConstants.USB_CLASS_PRINTER:       return "printer";
            case UsbConstants.USB_CLASS_MASS_STORAGE:  return "storage";
            case UsbConstants.USB_CLASS_HUB:           return "hub";
            case UsbConstants.USB_CLASS_CDC_DATA:      return "cdc-data";
            case UsbConstants.USB_CLASS_CSCID:         return "smartcard";
            case UsbConstants.USB_CLASS_CONTENT_SEC:   return "content-sec";
            case UsbConstants.USB_CLASS_VIDEO:         return "video";
            case UsbConstants.USB_CLASS_VENDOR_SPEC:   return "vendor";
            default: return "0x" + Integer.toHexString(cls);
        }
    }

    private void select(UsbDevice dev) {
        if (started) { append("bridge already running; restart app to switch device"); return; }
        if (usb.hasPermission(dev)) {
            openAndStart(dev);
        } else {
            int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            Intent i = new Intent(ACTION_PERM).setPackage(getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(this, 0, i, flags);
            usb.requestPermission(dev, pi);
            append("Requesting USB permission for "
                    + String.format("%04x:%04x", dev.getVendorId(), dev.getProductId()) + " ...");
        }
    }

    private synchronized void openAndStart(UsbDevice dev) {
        if (started) { append("bridge already running"); return; }
        UsbDeviceConnection c = usb.openDevice(dev);
        if (c == null) { append("openDevice() failed"); return; }
        conn = c;
        final int fd = c.getFileDescriptor();
        final String key = String.format("%04x:%04x", dev.getVendorId(), dev.getProductId());
        append("opened " + key + "  fd=" + fd);
        try {
            writeConfig(key);
        } catch (IOException e) {
            append("writing config.json failed: " + e);
            return;
        }
        started = true;
        exportedKey = key;
        buildDeviceList();
        final String sd = stateDir.getAbsolutePath();
        new Thread(new Runnable() {
            @Override public void run() {
                append("usbwire server starting (in-process), exporting " + key + " ...");
                int rc = Native.startServer(fd, sd, LISTEN);
                append("usbwire server exited rc=" + rc);
                started = false;
                exportedKey = null;
                ui.post(new Runnable() { @Override public void run() { buildDeviceList(); } });
            }
        }, "usbwire").start();
        tailLog();
    }

    private void writeConfig(String exportKey) throws IOException {
        String json = "{\n"
                + "  \"listen\": \"" + LISTEN + "\",\n"
                + "  \"export\": [\"" + exportKey + "\"],\n"
                + "  \"restore_on_release\": false,\n"
                + "  \"restore_delay_secs\": 5,\n"
                + "  \"trusted_subnets\": [\"192.168.0.0/16\", \"10.0.0.0/8\", \"172.16.0.0/12\"]\n"
                + "}\n";
        File cfg = new File(stateDir, "config.json");
        try (FileOutputStream o = new FileOutputStream(cfg)) {
            o.write(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void tailLog() {
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                File lf = new File(stateDir, "server.log");
                try {
                    if (lf.exists()) {
                        try (RandomAccessFile r = new RandomAccessFile(lf, "r")) {
                            if (r.length() < logPos) logPos = 0;
                            r.seek(logPos);
                            int n = (int) (r.length() - logPos);
                            if (n > 0) {
                                byte[] buf = new byte[n];
                                r.readFully(buf);
                                logPos = r.length();
                                appendUi(new String(buf, StandardCharsets.UTF_8));
                            }
                        }
                    }
                } catch (IOException ignored) {}
                ui.postDelayed(this, 1000);
            }
        }, 500);
    }

    private void append(final String s) {
        ui.post(new Runnable() {
            @Override public void run() { appendUi(s + "\n"); }
        });
    }

    private void appendUi(String s) {
        logView.append(s);
        scroll.post(new Runnable() {
            @Override public void run() { scroll.fullScroll(View.FOCUS_DOWN); }
        });
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        try { unregisterReceiver(permReceiver); } catch (Exception ignored) {}
        try { unregisterReceiver(hotplugReceiver); } catch (Exception ignored) {}
    }
}
