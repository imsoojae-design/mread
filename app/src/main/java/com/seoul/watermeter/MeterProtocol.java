package com.seoul.watermeter;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MeterProtocol {
    public static final int LONG_START  = 0x68;
    public static final int SHORT_START = 0x10;
    public static final int STOP_BYTE   = 0x16;
    public static final int C_REQ_UD2   = 0x5B;
    public static final int BAUD_RATE   = 1200;

    private static final int[] DIAMETER = {0,15,20,25,32,40,50,80,100,150,200,250,300};

    public static byte[] buildRequest(int addr) {
        int c = C_REQ_UD2, a = addr & 0xFF;
        return new byte[]{(byte)SHORT_START,(byte)c,(byte)a,(byte)((c+a)&0xFF),(byte)STOP_BYTE};
    }

    public static ParseResult parseLongFrame(byte[] data) {
        ParseResult r = new ParseResult();
        r.rawHex = toHex(data);
        r.timestamp = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        if (data.length < 14) { r.error = "길이 부족: "+data.length+"B"; return r; }
        if ((data[0]&0xFF)!=LONG_START||(data[3]&0xFF)!=LONG_START) { r.error="Start오류"; return r; }
        if ((data[data.length-1]&0xFF)!=STOP_BYTE) { r.error="Stop오류"; return r; }

        r.addr = data[5] & 0xFF;
        int udStart = 7;
        byte[] user = new byte[data.length - 9];
        System.arraycopy(data, udStart, user, 0, user.length);

        int calcChk = 0;
        for (int i = 4; i < data.length-2; i++) calcChk += (data[i]&0xFF);
        r.checksumOk = ((calcChk&0xFF) == (data[data.length-2]&0xFF));

        if (user.length < 11) { r.error="UserData짧음"; return r; }

        // 기물번호 BCD
        r.meterNo = parseMeterNo(new byte[]{user[1],user[2],user[3],user[4]});

        // 상태
        int status = user[5] & 0xFF;
        r.q3Exceed = (status&0x80)!=0;
        r.reverse  = (status&0x40)!=0;
        r.leak     = (status&0x20)!=0;
        r.battLow  = (status&0x04)!=0;

        // DIF/VIF
        int dif = user[6]&0xFF, vif = user[7]&0xFF;
        r.decimals = vif & 0x0F;
        int di = (dif>>4)&0xF;
        r.diameter = (di < DIAMETER.length) ? DIAMETER[di] : 0;

        // 검침값 BCD (수정된 파싱)
        r.reading = parseBcd(new byte[]{user[8],user[9],user[10],user[11]}, r.decimals);

        // UDF
        if (user.length >= 16) {
            int pv = user[12]&0xFF;
            r.protoVer = ((pv>>4)&0xF)+"."+( pv&0xF);
            int vm = user[13]&0xFF;
            r.verifyMonth = (vm>>4)*10+(vm&0xF);
            int mc = user[15]&0xFF;
            r.mfrCode = (mc>=32&&mc<127)?String.valueOf((char)mc):"?";
            r.hasUdf = true;
        }
        r.ok = true;
        return r;
    }

    private static double parseBcd(byte[] data, int decimals) {
        StringBuilder sb = new StringBuilder();
        for (int i = data.length-1; i >= 0; i--)
            sb.append(String.format("%02X", data[i]&0xFF));
        try { return Long.parseLong(sb.toString()) / Math.pow(10, decimals); }
        catch (NumberFormatException e) { return 0.0; }
    }

    private static String parseMeterNo(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (int i = data.length-1; i >= 0; i--)
            sb.append(String.format("%02X", data[i]&0xFF));
        String s = sb.toString();
        return s.substring(0,2)+"-"+s.substring(2);
    }

    public static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (byte b : data) { if(sb.length()>0)sb.append(' '); sb.append(String.format("%02X",b&0xFF)); }
        return sb.toString();
    }

    public static byte[] fromHex(String hex) {
        String[] parts = hex.trim().replaceAll("[,\\s]+"," ").split(" ");
        byte[] r = new byte[parts.length];
        for (int i=0;i<parts.length;i++) r[i]=(byte)Integer.parseInt(parts[i].trim(),16);
        return r;
    }

    public static int findFrameEnd(byte[] buf, int len) {
        for (int i=0;i<len-5;i++) {
            if ((buf[i]&0xFF)==LONG_START&&i+3<len&&(buf[i+3]&0xFF)==LONG_START) {
                int lf=buf[i+1]&0xFF, exp=lf+6;
                if (i+exp<=len&&(buf[i+exp-1]&0xFF)==STOP_BYTE) return i+exp;
            }
        }
        return -1;
    }

    public static class ParseResult {
        public boolean ok=false; public String error="",timestamp="",rawHex="";
        public int addr=0,diameter=0,decimals=3,verifyMonth=0;
        public double reading=0; public String meterNo="—",protoVer="",mfrCode="";
        public boolean q3Exceed,reverse,leak,battLow,checksumOk,hasUdf;

        public String statusString() {
            if (!q3Exceed&&!reverse&&!leak&&!battLow) return "정상";
            StringBuilder sb=new StringBuilder();
            if(q3Exceed)sb.append("Q3초과 ");if(reverse)sb.append("역류 ");
            if(leak)sb.append("누수 ");if(battLow)sb.append("배터리낮음");
            return sb.toString().trim();
        }
        public boolean hasWarning(){return q3Exceed||reverse||leak||battLow;}
        public String readingFmt(){return String.format(Locale.getDefault(),"%,."+decimals+"f",reading);}
        public String[] toCsvRow(){
            return new String[]{timestamp,meterNo,String.valueOf(diameter),
                String.valueOf(decimals),readingFmt(),statusString(),
                checksumOk?"정상":"오류",protoVer,
                hasUdf?verifyMonth+"월":"",mfrCode,rawHex};
        }
    }
}
