package com.nexoai.ontology.core.net;

import com.nexoai.ontology.core.exception.ErrorCode;
import com.nexoai.ontology.core.exception.OntologyException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides which hosts the server contacts on behalf of a tenant: connectors, webhooks and
 * notification channels. Only public addresses are allowed, so nobody can reach the database, a
 * metadata service or the internal network through them. A deployment can release single hosts.
 */
public record OutboundPolicy(
        /** Host names or addresses that may resolve to a private address. */
        List<String> allowedPrivateHosts,
        /** Hosts of the platform's own database and cache. They are refused even when they are public. */
        List<String> platformHosts) {

    private static final Pattern JDBC_HOST = Pattern.compile("jdbc:postgresql://([^/:?,]+)");

    @Configuration
    static class Registration {
        @Bean
        OutboundPolicy outboundPolicy(@Value("${nexo.outbound.allowed-private-hosts:}") List<String> allowed,
                                      @Value("${spring.datasource.url}") String database,
                                      @Value("${spring.data.redis.host}") String redis) {
            Matcher host = JDBC_HOST.matcher(database);
            return new OutboundPolicy(allowed.stream().map(h -> h.trim().toLowerCase(Locale.ROOT)).toList(),
                    host.find() ? List.of(host.group(1), redis) : List.of(redis));
        }
    }

    /** Resolves a host and returns its addresses, all of which are allowed. */
    public InetAddress[] resolve(String host) throws UnknownHostException {
        String name = host.toLowerCase(Locale.ROOT).replaceAll("^\\[|]$|\\.$", "");
        InetAddress[] addresses = InetAddress.getAllByName(name);
        if (allowedPrivateHosts.contains(name)) return addresses;
        for (InetAddress address : addresses) {
            if (!isPublic(address) || isPlatform(address)) throw blocked(host);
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
        if ((!isPublic(address) || isPlatform(address)) && !allowedPrivateHosts.contains(host.toLowerCase(Locale.ROOT))) throw blocked(host);
    }

    private boolean isPlatform(InetAddress address) {
        for (String host : platformHosts) {
            try {
                if (List.of(InetAddress.getAllByName(host)).contains(address)) return true;
            } catch (UnknownHostException e) {
                // A host that does not resolve cannot be the one that is contacted
            }
        }
        return false;
    }

    private static OntologyException blocked(String host) {
        return new OntologyException(ErrorCode.VALIDATION_FAILED, "The host " + host
                + " is not a public address. The operator can allow it with OUTBOUND_ALLOWED_PRIVATE_HOSTS.");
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
