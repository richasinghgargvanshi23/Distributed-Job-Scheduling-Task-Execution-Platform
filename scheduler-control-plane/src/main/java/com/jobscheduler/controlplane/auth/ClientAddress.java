package com.jobscheduler.controlplane.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The address that rate limits count for. A caller can send any header, so the one that names the visitor is read only
 * if the connection itself comes from the trusted proxy. In every other case the address of the connection counts.
 */
@Component
class ClientAddress {

    /**
     * Set by Cloudflare. X-Forwarded-For is no alternative, because Cloudflare keeps what the visitor sent in it.
     * In a test through a Quick Tunnel, it refused requests in which the visitor had set this header to an address.
     */
    static final String HEADER = "CF-Connecting-IP";

    private static final String OCTET = "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(\\." + OCTET + "){3}");
    private static final Pattern IPV6 = Pattern.compile("(?=.*:)[0-9a-fA-F:.]{2,45}");

    private final String trustedProxy;

    /** @param trustedProxy the one IPv4 address of the proxy; blank if there is none, and then no header is read */
    ClientAddress(@Value("${jobscheduler.security.trusted-proxy}") String trustedProxy) {
        if (!trustedProxy.isBlank() && !IPV4.matcher(trustedProxy).matches()) {
            throw new IllegalArgumentException("jobscheduler.security.trusted-proxy must be one IPv4 address");
        }
        this.trustedProxy = trustedProxy;
    }

    String of(HttpServletRequest request) {
        String connection = request.getRemoteAddr();
        if (!trustedProxy.isBlank() && trustedProxy.equals(connection)) {
            List<String> visitor = Collections.list(request.getHeaders(HEADER));
            // Anything unexpected falls back to the proxy's address, so that it is limited more strictly, not less.
            if (visitor.size() == 1 && isAddress(visitor.getFirst())) {
                return group(visitor.getFirst());
            }
        }
        return group(connection);
    }

    private static boolean isAddress(String value) {
        return IPV4.matcher(value).matches() || IPV6.matcher(value).matches() && !group(value).equals(value);
    }

    /** One customer usually gets a whole IPv6 /64 network, so counting single addresses would be no limit at all. */
    private static String group(String address) {
        if (!IPV6.matcher(address).matches()) {
            return address;
        }
        try {
            // With a colon in it, Java never looks the value up as a name.
            byte[] bytes = InetAddress.getByName(address).getAddress();
            if (bytes.length == 4) {
                return InetAddress.getByAddress(bytes).getHostAddress();
            }
            Arrays.fill(bytes, 8, 16, (byte) 0);
            return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
        } catch (UnknownHostException e) {
            return address;
        }
    }
}
