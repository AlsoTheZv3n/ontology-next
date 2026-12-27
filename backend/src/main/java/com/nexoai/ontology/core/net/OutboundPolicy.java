package com.nexoai.ontology.core.net;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;

/**
 * Decides which hosts the server contacts on behalf of a tenant: connectors, webhooks and
 * notification channels. Only public addresses are allowed, so nobody can reach the database, a
 * metadata service or the internal network through them. A deployment can release single hosts.
 */
@ConfigurationProperties("nexo.outbound")
public record OutboundPolicy(
        /** Host names or addresses that may resolve to a private address. */
        @DefaultValue List<String> allowedPrivateHosts) {

    @Configuration
    @EnableConfigurationProperties(OutboundPolicy.class)
    static class Registration {}

    /** Resolves a host and returns its addresses, all of which are allowed. */
    public InetAddress[] resolve(String host) throws UnknownHostException {
        String name = host.toLowerCase(Locale.ROOT).replaceAll("^\\[|]$|\\.$", "");
        InetAddress[] addresses = InetAddress.getAllByName(name);
        if (allowedPrivateHosts.contains(name)) return addresses;
        for (InetAddress address : addresses) {
            if (!isPublic(address)) throw blocked(host);
        }
        return addresses;
    }

    /** Fails with a message for the user when the host is unknown or not allowed. */
    public void check(String host) {
        if (host == null || host.isBlank()) throw new OntologyException(ErrorCode.VALIDATION_FAILED, "The address has no host");
        try {
            resolve(host);
        } catch (UnknownHostException e) {
            throw new OntologyException(ErrorCode.VALIDATION_FAILED, "Unknown host: " + host);
        }
    }

    /** For an address that was resolved elsewhere, right before the connection is made. */
    public void checkAddress(String host, InetAddress address) {
        if (!isPublic(address) && !allowedPrivateHosts.contains(host.toLowerCase(Locale.ROOT))) throw blocked(host);
    }

    private static OntologyException blocked(String host) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, "The host " + host
                + " is not public. The operator can allow it with OUTBOUND_ALLOWED_PRIVATE_HOSTS.");
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] b = address.getAddress();
        int first = b[0] & 0xff, second = b[1] & 0xff;
        if (address instanceof Inet4Address) {
            return first != 0 && first < 240
                    && !(first == 100 && second >= 64 && second < 128)          // carrier-grade NAT
                    && !(first == 192 && second == 0 && (b[2] & 0xff) == 0)     // protocol assignments
                    && !(first == 198 && (second == 18 || second == 19));       // benchmarking
        }
        if (address instanceof Inet6Address) {
            if ((first & 0xfe) == 0xfc) return false;                           // unique local
            // Addresses that carry an IPv4 address: 64:ff9b::/96 (NAT64) and 2002::/16 (6to4)
            if (first == 0x00 && second == 0x64) return isPublic(embedded(b, 12));
            if (first == 0x20 && second == 0x02) return isPublic(embedded(b, 2));
        }
        return true;
    }

    private static InetAddress embedded(byte[] address, int offset) {
        try {
            return InetAddress.getByAddress(new byte[]{address[offset], address[offset + 1], address[offset + 2], address[offset + 3]});
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }
}
