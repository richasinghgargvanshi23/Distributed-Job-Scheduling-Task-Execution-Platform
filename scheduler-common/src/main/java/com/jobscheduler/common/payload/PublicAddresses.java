package com.jobscheduler.common.payload;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;

/** Decides which addresses jobs may call, so that they cannot be used to reach the internal network. */
public final class PublicAddresses {

    private PublicAddresses() {
    }

    public static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        return switch (address) {
            case Inet4Address v4 -> isPublic(v4.getAddress());
            case Inet6Address v6 -> isPublicV6(v6.getAddress());
            default -> false;
        };
    }

    /**
     * Covers the ranges that {@link InetAddress} does not recognise: those of the IANA special-purpose registry, and
     * the address at which Azure serves metadata to its virtual machines although it lies in a public range.
     */
    private static boolean isPublic(byte[] v4) {
        int first = v4[0] & 0xff;
        int second = v4[1] & 0xff;
        int third = v4[2] & 0xff;
        int fourth = v4[3] & 0xff;
        boolean reserved = first == 0
                || first == 100 && second >= 64 && second <= 127
                || first == 192 && second == 0 && (third == 0 || third == 2)
                || first == 192 && second == 88 && third == 99
                || first == 198 && (second == 18 || second == 19)
                || first == 198 && second == 51 && third == 100
                || first == 203 && second == 0 && third == 113
                || first >= 240;
        boolean azureMetadata = first == 168 && second == 63 && third == 129 && fourth == 16;
        return !reserved && !azureMetadata;
    }

    /**
     * Accepts only global unicast (2000::/3) without 6to4 (2002::/16) and the protocol assignments (2001::/23), whose
     * Teredo addresses can also wrap a private IPv4 address, and without the ranges for documentation.
     */
    private static boolean isPublicV6(byte[] v6) {
        int first = (v6[0] & 0xff) << 8 | v6[1] & 0xff;
        int second = (v6[2] & 0xff) << 8 | v6[3] & 0xff;
        boolean globalUnicast = (first & 0xe000) == 0x2000;
        boolean special = first == 0x2002
                || first == 0x2001 && (second < 0x0200 || second == 0x0db8)
                || first == 0x3fff && second < 0x1000;
        return globalUnicast && !special;
    }
}
