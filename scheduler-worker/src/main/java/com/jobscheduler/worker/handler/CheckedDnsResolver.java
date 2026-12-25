package com.jobscheduler.worker.handler;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.function.Predicate;
import org.apache.hc.client5.http.DnsResolver;

/**
 * Resolves the host of a connection and refuses it if any of its addresses is not allowed. The HTTP client connects to
 * the very addresses returned here and does not look the name up again, so a DNS server that changes its answer after
 * the check (DNS rebinding) gains nothing.
 */
final class CheckedDnsResolver implements DnsResolver {

    /** Looks up the addresses of a name, or parses an address. */
    interface Lookup {
        InetAddress[] addressesOf(String host) throws UnknownHostException;
    }

    static final class ForbiddenAddressException extends UnknownHostException {

        private static final long serialVersionUID = 1L;

        private ForbiddenAddressException(String host) {
            super(host);
        }
    }

    private final Lookup lookup;
    private final Predicate<InetAddress> allowed;

    CheckedDnsResolver(Lookup lookup, Predicate<InetAddress> allowed) {
        this.lookup = lookup;
        this.allowed = allowed;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress[] addresses = lookup.addressesOf(host);
        for (InetAddress address : addresses) {
            if (!allowed.test(address)) {
                throw new ForbiddenAddressException(host);
            }
        }
        return addresses;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host;
    }
}
