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
    private boolean isConnected = false, isReading = false;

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
        registerReceiver(usbReceiver, new IntentFilter(ACTION_USB_PERMISSION), Context.RECEIVER_NOT_EXPORTED);
    }

    private void setupViewPager() {
        ViewPager2 vp = findViewById(R.id.viewPager);
        TabLayout tl = findViewById(R.id.tabLayout);
        vp.setAdapter(new FragmentStateAdapter(this) {
            public int getItemCount() { return 3; }
            public Fragment createFragment(int pos) {
                switch(pos) {
                    case 0: readFragment=new ReadFragment(); return readFragment;
                    case 1: hexFragment=new HexFragment(); return hexFragment;
                    default: logFragment=new LogFragment(); return logFragment;
                }
            }
        });
        new TabLayoutMediator(tl, vp, (tab,pos)->tab.setText(TAB_TITLES[pos])).attach();
    }

    public void connectUsb() {
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
        if (drivers.isEmpty()) { toast("USB 시리얼 장치 없음"); return; }
        UsbDevice dev = drivers.get(0).getDevice();
        if (!usbManager.hasPermission(dev)) {
            PendingIntent pi = PendingIntent.getBroadcast(this,0,new Intent(ACTION_USB_PERMISSION),PendingIntent.FLAG_IMMUTABLE);
            usbManager.requestPermission(dev, pi);
            return;
        }
        openPort(drivers.get(0));
    }

    private void openPort(UsbSerialDriver driver) {
        try {
            android.hardware.usb.UsbDeviceConnection conn = usbManager.openDevice(driver.getDevice());
            serialPort = driver.getPorts().get(0);
            serialPort.open(conn);
            serialPort.setParameters(MeterProtocol.BAUD_RATE, UsbSerialPort.DATABITS_8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            isConnected = true;
            startReading();
            mainHandler.post(()->{ if(readFragment!=null)readFragment.onConnected(true); });
            addLog("연결됨: "+driver.getDevice().getProductName(), "OK");
        } catch (IOException e) { addLog("연결 실패: "+e.getMessage(), "ERR"); }
    }

    public void disconnectUsb() {
        stopAutoTimer(); isReading = false;
        if (serialPort!=null) { try{serialPort.close();}catch(IOException ignored){} serialPort=null; }
        isConnected = false;
        mainHandler.post(()->{ if(readFragment!=null)readFragment.onConnected(false); });
        addLog("연결 해제", "WARN");
    }

    private void startReading() {
        isReading = true;
        byte[] buf = new byte[256], acc = new byte[512];
        int[] accLen = {0};
        executor.execute(()->{
            while (isReading && serialPort!=null) {
                try {
                    int n = serialPort.read(buf, 100);
                    if (n>0) {
                        System.arraycopy(buf,0,acc,accLen[0],n); accLen[0]+=n;
                        int end = MeterProtocol.findFrameEnd(acc, accLen[0]);
                        if (end>0) {
                            byte[] frame = new byte[end];
                            System.arraycopy(acc,0,frame,0,end);
                            accLen[0]-=end;
                            System.arraycopy(acc,end,acc,0,accLen[0]);
                            MeterProtocol.ParseResult r = MeterProtocol.parseLongFrame(frame);
                            mainHandler.post(()->handleResult(r));
                        }
                        if (accLen[0]>400) accLen[0]=0;
                    }
                } catch (IOException e) { mainHandler.post(()->disconnectUsb()); break; }
            }
        });
    }

    public void sendRequest(int addr) {
        if (!isConnected) { toast("먼저 연결하세요"); return; }
        byte[] frame = MeterProtocol.buildRequest(addr);
        executor.execute(()->{
            try { serialPort.write(frame,500); mainHandler.post(()->addLog("→ REQ_UD2 (주소"+addr+"): "+MeterProtocol.toHex(frame),"HEX")); }
            catch (IOException e) { mainHandler.post(()->addLog("전송 실패: "+e.getMessage(),"ERR")); }
        });
    }

    public void setAutoInterval(int ms, int addr) {
        stopAutoTimer();
        if (ms>0) {
            autoRunnable=()->{if(isConnected)sendRequest(addr); autoHandler.postDelayed(autoRunnable,ms);};
            autoHandler.postDelayed(autoRunnable, ms);
        }
    }
    public void stopAutoTimer() { if(autoRunnable!=null){autoHandler.removeCallbacks(autoRunnable);autoRunnable=null;} }

    public void handleResult(MeterProtocol.ParseResult r) {
        if (!r.ok) { addLog("파싱 오류: "+r.error,"ERR"); return; }
        history.add(0,r);
        if (readFragment!=null) readFragment.updateReading(r);
        addLog("["+r.timestamp+"] "+r.meterNo+" = "+r.readingFmt()+" ㎥ | "+r.statusString()+(r.checksumOk?"":" | 체크섬오류"), r.hasWarning()?"WARN":"OK");
    }

    public void addLog(String msg, String level) {
        mainHandler.post(()->{ if(logFragment!=null)logFragment.addLog(msg,level); });
    }

    public boolean isConnected() { return isConnected; }
    private void toast(String m){ mainHandler.post(()->Toast.makeText(this,m,Toast.LENGTH_SHORT).show()); }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        public void onReceive(Context ctx, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction()) && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED,false)) {
                List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
                if (!drivers.isEmpty()) openPort(drivers.get(0));
            }
        }
    };

    @Override protected void onDestroy() {
        super.onDestroy(); disconnectUsb(); executor.shutdown();
        try{unregisterReceiver(usbReceiver);}catch(Exception ignored){} instance=null;
    }
}
