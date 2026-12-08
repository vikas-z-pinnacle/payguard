package com.payguard.notification.domain;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * SSRF guard for merchant-supplied webhook URLs (ADR-0013 §7). Applied to every address a host
 * name resolves to, at connect time, so a name that later re-points at an internal address
 * (DNS rebinding) is still refused.
 */
public final class EgressPolicy {

    private EgressPolicy() {}

    public static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) return isPublicV4(b);
        if (address instanceof Inet6Address) {
            int first = b[0] & 0xff;
            if ((first & 0xfe) == 0xfc) return false;                 // fc00::/7 unique local
            if (first == 0xfe && (b[1] & 0xc0) == 0xc0) return false; // fec0::/10 site local (deprecated)
            if (isMappedOrCompatibleV4(b)) return isPublicV4(new byte[]{b[12], b[13], b[14], b[15]});
            if (first == 0x20 && b[1] == 0x01 && b[2] == 0x0d && (b[3] & 0xff) == 0xb8) return false; // 2001:db8::/32 docs
            if (first == 0x00 && b[1] == 0x64 && b[2] == (byte) 0xff && b[3] == (byte) 0x9b) return false; // 64:ff9b::/96 NAT64
            return true;
        }
        return false;
    }

    private static boolean isPublicV4(byte[] b) {
        int a0 = b[0] & 0xff, a1 = b[1] & 0xff, a2 = b[2] & 0xff;
        if (a0 == 0 || a0 == 10 || a0 == 127) return false;              // this network, private, loopback
        if (a0 == 100 && (a1 & 0xc0) == 64) return false;                // 100.64.0.0/10 carrier-grade NAT
        if (a0 == 169 && a1 == 254) return false;                        // link local, cloud metadata
        if (a0 == 172 && (a1 & 0xf0) == 16) return false;                // 172.16.0.0/12
        if (a0 == 192 && a1 == 168) return false;                        // 192.168.0.0/16
        if (a0 == 192 && a1 == 0 && (a2 == 0 || a2 == 2)) return false;  // IETF protocol assignments, TEST-NET-1
        if (a0 == 198 && (a1 == 18 || a1 == 19)) return false;           // benchmarking
        if (a0 == 198 && a1 == 51 && a2 == 100) return false;            // TEST-NET-2
        if (a0 == 203 && a1 == 0 && a2 == 113) return false;             // TEST-NET-3
        return a0 < 224;                                                 // multicast and reserved
    }

    private static boolean isMappedOrCompatibleV4(byte[] b) {
        for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
        return (b[10] == (byte) 0xff && b[11] == (byte) 0xff) || (b[10] == 0 && b[11] == 0 && (b[12] != 0 || b[13] != 0));
    }
}
