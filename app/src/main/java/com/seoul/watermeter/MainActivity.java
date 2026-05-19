public void connectUsb() {
    // CH34x 드라이버 명시적 등록
    com.hoho.android.usbserial.driver.UsbSerialProber prober =
        new com.hoho.android.usbserial.driver.UsbSerialProber(
            com.hoho.android.usbserial.driver.UsbSerialProber.getDefaultProbeTable());

    List<UsbSerialDriver> drivers = prober.findAllDrivers(usbManager);

    // 드라이버 못 찾으면 연결된 USB 장치 목록 로그 출력
    if (drivers.isEmpty()) {
        android.util.Log.d("USB", "No drivers found");
        // 연결된 모든 USB 장치 확인
        for (UsbDevice dev : usbManager.getDeviceList().values()) {
            addLog("USB장치: VID="+dev.getVendorId()+" PID="+dev.getProductId()
                +" "+dev.getProductName(), "WARN");
        }
        addLog("지원 드라이버 없음 — VID/PID 확인 필요", "ERR");
        return;
    }

    UsbDevice dev = drivers.get(0).getDevice();
    addLog("드라이버 발견: "+dev.getProductName()
        +" VID="+dev.getVendorId()+" PID="+dev.getProductId(), "OK");

    if (!usbManager.hasPermission(dev)) {
        PendingIntent pi = PendingIntent.getBroadcast(this, 0,
            new Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE);
        usbManager.requestPermission(dev, pi);
        addLog("USB 권한 요청 중...", "INFO");
        return;
    }
    openPort(drivers.get(0));
}
