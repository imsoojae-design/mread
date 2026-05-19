package com.seoul.watermeter;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.Fragment;
import androidx.viewpager2.adapter.FragmentStateAdapter;
import androidx.viewpager2.widget.ViewPager2;

import com.google.android.material.tabs.TabLayout;
import com.google.android.material.tabs.TabLayoutMediator;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final String ACTION_USB_PERMISSION = "com.seoul.watermeter.USB_PERMISSION";
    private static final String[] TAB_TITLES = {"검침", "HEX 파싱", "로그"};

    public static MainActivity instance;
    public List<MeterProtocol.ParseResult> history = new ArrayList<>();

    private UsbManager usbManager;
    private UsbSerialPort serialPort;
    private ExecutorService executor;
    private Handler mainHandler;
    private Handler autoHandler;
    private Runnable autoRunnable;
    private boolean isConnected = false;
    private boolean isReading = false;

    private ReadFragment readFragment;
    private HexFragment hexFragment;
    private LogFragment logFragment;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        instance = this;
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        executor = Executors.newSingleThreadExecutor();
        mainHandler = new Handler(Looper.getMainLooper());
        autoHandler = new Handler(Looper.getMainLooper());
        setupViewPager();
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
    }

    private void setupViewPager() {
        ViewPager2 vp = findViewById(R.id.viewPager);
        TabLayout tl = findViewById(R.id.tabLayout);
        vp.setAdapter(new FragmentStateAdapter(this) {
            public int getItemCount() { return 3; }
            public Fragment createFragment(int pos) {
                switch (pos) {
                    case 0: readFragment = new ReadFragment(); return readFragment;
                    case 1: hexFragment = new HexFragment(); return hexFragment;
                    default: logFragment = new LogFragment(); return logFragment;
                }
            }
        });
        new TabLayoutMediator(tl, vp, (tab, pos) -> tab.setText(TAB_TITLES[pos])).attach();
    }

    public void connectUsb() {
    // CH340 드라이버 직접 등록
    com.hoho.android.usbserial.driver.ProbeTable customTable =
        new com.hoho.android.usbserial.driver.ProbeTable();
    customTable.addProduct(0x1A86, 0x7523,
        com.hoho.android.usbserial.driver.Ch34xSerialDriver.class);
    customTable.addProduct(0x1A86, 0x5523,
        com.hoho.android.usbserial.driver.Ch34xSerialDriver.class);

    com.hoho.android.usbserial.driver.UsbSerialProber prober =
        new com.hoho.android.usbserial.driver.UsbSerialProber(customTable);

    Map<String, UsbDevice> deviceList = usbManager.getDeviceList();
    if (deviceList.isEmpty()) {
        addLog("USB 장치 없음", "ERR");
        return;
    }
    for (UsbDevice dev : deviceList.values()) {
        addLog("USB: " + dev.getProductName()
            + " VID=0x" + Integer.toHexString(dev.getVendorId()).toUpperCase()
            + " PID=0x" + Integer.toHexString(dev.getProductId()).toUpperCase(), "WARN");
    }

    List<UsbSerialDriver> drivers = prober.findAllDrivers(usbManager);
    if (drivers.isEmpty()) {
        // 기본 프로버도 시도
        drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
    }
    if (drivers.isEmpty()) {
        addLog("드라이버 없음 — CH340 VID/PID 직접 매핑 실패", "ERR");
        return;
    }

    UsbDevice dev = drivers.get(0).getDevice();
    addLog("드라이버 발견: " + dev.getProductName(), "OK");

    if (!usbManager.hasPermission(dev)) {
        PendingIntent pi = PendingIntent.getBroadcast(this, 0,
            new Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE);
        usbManager.requestPermission(dev, pi);
        addLog("권한 요청 중...", "INFO");
        return;
    }
    openPort(drivers.get(0));
}

    private void openPort(UsbSerialDriver driver) {
        try {
            android.hardware.usb.UsbDeviceConnection conn =
                usbManager.openDevice(driver.getDevice());
            if (conn == null) {
                addLog("장치 열기 실패 — 권한 없음", "ERR");
                return;
            }
            serialPort = driver.getPorts().get(0);
            serialPort.open(conn);
            serialPort.setParameters(MeterProtocol.BAUD_RATE,
                UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE);
            isConnected = true;
            startReading();
            mainHandler.post(() -> {
                if (readFragment != null) readFragment.onConnected(true);
            });
            addLog("연결됨: " + driver.getDevice().getProductName()
                + " (" + MeterProtocol.BAUD_RATE + " bps 8N1)", "OK");
        } catch (IOException e) {
            addLog("연결 실패: " + e.getMessage(), "ERR");
        }
    }

    public void disconnectUsb() {
        stopAutoTimer();
        isReading = false;
        if (serialPort != null) {
            try { serialPort.close(); } catch (IOException ignored) {}
            serialPort = null;
        }
        isConnected = false;
        mainHandler.post(() -> {
            if (readFragment != null) readFragment.onConnected(false);
        });
        addLog("연결 해제", "WARN");
    }

    private void startReading() {
        isReading = true;
        byte[] buf = new byte[256];
        byte[] acc = new byte[512];
        int[] accLen = {0};
        executor.execute(() -> {
            while (isReading && serialPort != null) {
                try {
                    int n = serialPort.read(buf, 100);
                    if (n > 0) {
                        System.arraycopy(buf, 0, acc, accLen[0], n);
                        accLen[0] += n;
                        int end = MeterProtocol.findFrameEnd(acc, accLen[0]);
                        if (end > 0) {
                            byte[] frame = new byte[end];
                            System.arraycopy(acc, 0, frame, 0, end);
                            accLen[0] -= end;
                            System.arraycopy(acc, end, acc, 0, accLen[0]);
                            MeterProtocol.ParseResult r =
                                MeterProtocol.parseLongFrame(frame);
                            mainHandler.post(() -> handleResult(r));
                        }
                        if (accLen[0] > 400) accLen[0] = 0;
                    }
                } catch (IOException e) {
                    mainHandler.post(this::disconnectUsb);
                    break;
                }
            }
        });
    }

    public void sendRequest(int addr) {
        if (!isConnected) { toast("먼저 연결하세요"); return; }
        byte[] frame = MeterProtocol.buildRequest(addr);
        executor.execute(() -> {
            try {
                serialPort.write(frame, 500);
                mainHandler.post(() ->
                    addLog("→ REQ_UD2 (주소" + addr + "): "
                        + MeterProtocol.toHex(frame), "HEX")
                );
            } catch (IOException e) {
                mainHandler.post(() ->
                    addLog("전송 실패: " + e.getMessage(), "ERR")
                );
            }
        });
    }

    public void setAutoInterval(int ms, int addr) {
        stopAutoTimer();
        if (ms > 0) {
            autoRunnable = () -> {
                if (isConnected) sendRequest(addr);
                autoHandler.postDelayed(autoRunnable, ms);
            };
            autoHandler.postDelayed(autoRunnable, ms);
        }
    }

    public void stopAutoTimer() {
        if (autoRunnable != null) {
            autoHandler.removeCallbacks(autoRunnable);
            autoRunnable = null;
        }
    }

    public void handleResult(MeterProtocol.ParseResult r) {
        if (!r.ok) { addLog("파싱 오류: " + r.error, "ERR"); return; }
        history.add(0, r);
        if (readFragment != null) readFragment.updateReading(r);
        addLog("[" + r.timestamp + "] " + r.meterNo + " = "
            + r.readingFmt() + " ㎥ | " + r.statusString()
            + (r.checksumOk ? "" : " | 체크섬오류"),
            r.hasWarning() ? "WARN" : "OK");
    }

    public void addLog(String msg, String level) {
        mainHandler.post(() -> {
            if (logFragment != null) logFragment.addLog(msg, level);
        });
    }

    public boolean isConnected() { return isConnected; }

    private void toast(String m) {
        mainHandler.post(() ->
            Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
        );
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                if (intent.getBooleanExtra(
                        UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                    List<UsbSerialDriver> drivers =
                        UsbSerialProber.getDefaultProber()
                            .findAllDrivers(usbManager);
                    if (!drivers.isEmpty()) openPort(drivers.get(0));
                } else {
                    addLog("USB 권한 거부됨", "ERR");
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                addLog("USB 장치 연결됨 — 연결 버튼을 누르세요", "INFO");
            }
        }
    };

    @Override
    protected void onDestroy() {
        super.onDestroy();
        disconnectUsb();
        executor.shutdown();
        try { unregisterReceiver(usbReceiver); } catch (Exception ignored) {}
        instance = null;
    }
}
