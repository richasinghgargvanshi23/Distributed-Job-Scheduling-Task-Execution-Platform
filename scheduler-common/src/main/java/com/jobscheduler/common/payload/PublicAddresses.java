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

    /** Covers the reserved ranges that {@link InetAddress} does not recognise. */
    private static boolean isPublic(byte[] v4) {
        int first = v4[0] & 0xff;
        int second = v4[1] & 0xff;
        int third = v4[2] & 0xff;
        boolean reserved = first == 0
                || first == 100 && second >= 64 && second <= 127
                || first == 192 && second == 0 && third == 0
                || first == 198 && (second == 18 || second == 19)
                || first >= 240;
        return !reserved;
    }

    /** Accepts only global unicast (2000::/3), excluding 6to4 (2002::/16), which can wrap a private IPv4 address. */
    private static boolean isPublicV6(byte[] v6) {
        boolean globalUnicast = (v6[0] & 0xe0) == 0x20;
        boolean sixToFour = v6[0] == 0x20 && v6[1] == 0x02;
        return globalUnicast && !sixToFour;
    }
}
