package com.example.remotebot;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class NetScanner {

    public static String scanLan() {
        try {
            String myIp = null;
            Enumeration<NetworkInterface> nets = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(nets)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress ia : Collections.list(ni.getInetAddresses())) {
                    if (!ia.isLoopbackAddress() && ia.getHostAddress().contains(".")) {
                        myIp = ia.getHostAddress();
                        break;
                    }
                }
                if (myIp != null) break;
            }
            if (myIp == null) return "No IPv4 interface";
            String prefix = myIp.substring(0, myIp.lastIndexOf('.') + 1);

            ExecutorService pool = Executors.newFixedThreadPool(64);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 1; i < 255; i++) {
                final String addr = prefix + i;
                futures.add(pool.submit((Callable<String>) () -> {
                    try {
                        InetAddress a = InetAddress.getByName(addr);
                        if (a.isReachable(400)) return addr;
                    } catch (Exception ignored) {}
                    return null;
                }));
            }
            StringBuilder sb = new StringBuilder("LAN scan from " + myIp + ":\n");
            int count = 0;
            for (Future<String> f : futures) {
                try {
                    String hit = f.get(1, TimeUnit.SECONDS);
                    if (hit != null) { sb.append(hit).append("\n"); count++; }
                } catch (Exception ignored) {}
            }
            pool.shutdownNow();
            sb.append("found ").append(count).append(" hosts");
            return sb.toString();
        } catch (Exception e) {
            return "Scan error: " + e.getMessage();
        }
    }
}