package com.iso.vmplayer;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.TextView;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

public class MainActivity extends Activity {
    private static final int PICK_ISO_REQUEST = 101;
    private static final String ACTION_USB_PERMISSION = "com.iso.vmplayer.USB_PERMISSION";

    TextView statusText;
    WebView vncWebView;
    ParcelFileDescriptor isoPfd;
    UsbDeviceConnection usbConnection;
    int usbFd = -1;
    Process qemuProcess;

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                synchronized (this) {
                    UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
                        usbConnection = manager.openDevice(device);
                        if (usbConnection != null) {
                            usbFd = usbConnection.getFileDescriptor();
                            statusText.setText("USB Wi-Fi Connected! (FD: " + usbFd + ")");
                        }
                    } else {
                        statusText.setText("USB Permission Denied");
                    }
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        statusText = findViewById(R.id.statusText);
        vncWebView = findViewById(R.id.vncWebView);

        WebSettings ws = vncWebView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        vncWebView.setWebViewClient(new WebViewClient());

        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }

        findViewById(R.id.btnSelectIso).setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, PICK_ISO_REQUEST);
        });

        findViewById(R.id.btnConnectUsb).setOnClickListener(v -> requestUsbDevice());

        findViewById(R.id.btnBootVm).setOnClickListener(v -> startQemuVm());

        findViewById(R.id.btnStopVm).setOnClickListener(v -> {
            if (qemuProcess != null) qemuProcess.destroy();
            statusText.setText("VM Stopped");
        });
    }

    private void requestUsbDevice() {
        UsbManager manager = (UsbManager) getSystemService(Context.USB_SERVICE);
        HashMap<String, UsbDevice> deviceList = manager.getDeviceList();
        if (deviceList.isEmpty()) {
            statusText.setText("No OTG USB Device Found!");
            return;
        }
        UsbDevice device = deviceList.values().iterator().next();
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
        PendingIntent pi = PendingIntent.getBroadcast(this, 0, new Intent(ACTION_USB_PERMISSION), flags);
        manager.requestPermission(device, pi);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_ISO_REQUEST && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            try {
                if (isoPfd != null) isoPfd.close();
                isoPfd = getContentResolver().openFileDescriptor(uri, "r");
                statusText.setText("ISO Loaded! (FD: " + isoPfd.getFd() + ")");
            } catch (Exception e) {
                statusText.setText("ISO Error: " + e.getMessage());
            }
        }
    }

    private void startQemuVm() {
        if (isoPfd == null) {
            statusText.setText("Pehle .ISO file select karein!");
            return;
        }
        new Thread(() -> {
            try {
                String nativeDir = getApplicationInfo().nativeLibraryDir;
                String qemuBin = nativeDir + "/libqemu.so";
                String biosFile = nativeDir + "/libuefi.so";

                int isoFdNum = isoPfd.detachFd();
                List<String> cmd = new ArrayList<>();
                cmd.add(qemuBin);
                cmd.add("-M"); cmd.add("virt");
                cmd.add("-cpu"); cmd.add("cortex-a72");
                cmd.add("-m"); cmd.add("2048");
                cmd.add("-smp"); cmd.add("4");
                if (new File(biosFile).exists()) {
                    cmd.add("-bios"); cmd.add(biosFile);
                }
                cmd.add("-device"); cmd.add("ramfb");
                cmd.add("-device"); cmd.add("qemu-xhci");
                cmd.add("-device"); cmd.add("usb-kbd");
                cmd.add("-device"); cmd.add("usb-tablet");
                cmd.add("-drive"); cmd.add("file=/proc/self/fd/" + isoFdNum + ",media=cdrom,readonly=on");
                cmd.add("-vnc"); cmd.add("127.0.0.1:1,websocket=5902");

                if (usbFd != -1) {
                    cmd.add("-device");
                    cmd.add("usb-host,hostdevice=/proc/self/fd/" + usbFd);
                }

                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.environment().put("LD_LIBRARY_PATH", nativeDir);
                qemuProcess = pb.start();

                runOnUiThread(() -> {
                    statusText.setText("Booting ARM64 ISO... (Display Loading)");
                    vncWebView.postDelayed(() -> {
                        vncWebView.loadUrl("file:///android_asset/novnc/vnc_lite.html?host=127.0.0.1&port=5902&autoconnect=true&scale=true");
                    }, 3000);
                });
            } catch (Exception e) {
                runOnUiThread(() -> statusText.setText("Boot Failed: " + e.getMessage()));
            }
        }).start();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterReceiver(usbReceiver);
        if (qemuProcess != null) qemuProcess.destroy();
    }
}
