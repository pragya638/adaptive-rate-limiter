package com.example.ratelimiter.api;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Blocks server-side request forgery (SSRF) targets: non-HTTP schemes,
 * loopback, private, link-local, unique-local, carrier-grade NAT and cloud
 * metadata addresses.
 */
@Component
public class SsrfGuard {

    private static final Logger log = LoggerFactory.getLogger(SsrfGuard.class);

    private static final Set<String> BLOCKED_HOSTS = Set.of(
            "localhost",
            "metadata",
            "metadata.google.internal",
            "metadata.goog",
            "instance-data");

    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");
    private static final String LOCAL_STUB_SCHEME = "http";
    private static final String LOCAL_STUB_HOST = "127.0.0.1";
    private static final int LOCAL_STUB_PORT = 9090;
    private static final String LOCAL_STUB_PATH = "/ping";

    private final boolean allowUnsafeTargets;
    private final boolean allowLocalStub;

    public SsrfGuard(boolean allowUnsafeTargets) {
        this(allowUnsafeTargets, false);
    }

    @Autowired
    public SsrfGuard(@Value("${app.outbound.allow-unsafe-targets:false}") boolean allowUnsafeTargets,
            @Value("${app.outbound.allow-local-stub:false}") boolean allowLocalStub) {
        this.allowUnsafeTargets = allowUnsafeTargets;
        this.allowLocalStub = allowLocalStub;
        if (allowUnsafeTargets) {
            log.warn("app.outbound.allow-unsafe-targets is enabled; SSRF protection is bypassed. "
                    + "Never enable this in production.");
        }
        if (allowLocalStub && !allowUnsafeTargets) {
            log.warn("app.outbound.allow-local-stub is enabled; only the exact local stub {}://{}:{}{} is allowed as a loopback exception.",
                    LOCAL_STUB_SCHEME, LOCAL_STUB_HOST, LOCAL_STUB_PORT, LOCAL_STUB_PATH);
        }
    }

    public URI validate(String rawUrl) {
        return resolve(rawUrl).uri();
    }

    public ResolvedTarget resolve(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new InvalidTargetException("Target URL must not be blank.");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException ex) {
            throw new InvalidTargetException("Target URL is not a valid URI: " + ex.getMessage(), ex);
        }
        return resolve(uri);
    }

    public ResolvedTarget resolve(URI uri) {
        if (uri == null) {
            throw new InvalidTargetException("Target URL must not be blank.");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !ALLOWED_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new InvalidTargetException("Only http and https target URLs are allowed.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new InvalidTargetException("Target URL must include a host.");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new InvalidTargetException("Target URL must not include user info.");
        }
        if (allowUnsafeTargets) {
            return new ResolvedTarget(uri, resolveAddresses(host));
        }
        rejectBlockedHostName(host);
        List<InetAddress> stubAddresses = allowedLocalStubAddresses(uri, scheme, host);
        if (stubAddresses != null) {
            return new ResolvedTarget(uri, stubAddresses);
        }
        List<InetAddress> addresses = resolveAddresses(host);
        for (InetAddress address : addresses) {
            if (isUnsafe(address)) {
                throw new InvalidTargetException(
                        "Target host resolves to a blocked internal address: " + address.getHostAddress());
            }
        }
        return new ResolvedTarget(uri, addresses);
    }

    public void validateRedirect(URI redirect) {
        validate(redirect.toString());
    }

    private List<InetAddress> allowedLocalStubAddresses(URI uri, String scheme, String host) {
        if (!allowLocalStub) {
            return null;
        }
        if (!LOCAL_STUB_SCHEME.equalsIgnoreCase(scheme)) {
            return null;
        }
        if (!LOCAL_STUB_HOST.equals(host)) {
            return null;
        }
        if (uri.getPort() != LOCAL_STUB_PORT) {
            return null;
        }
        if (!LOCAL_STUB_PATH.equals(uri.getRawPath())) {
            return null;
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return null;
        }
        List<InetAddress> addresses = resolveAddresses(host);
        for (InetAddress address : addresses) {
            if (!(address instanceof Inet4Address)
                    || !LOCAL_STUB_HOST.equals(address.getHostAddress())
                    || !address.isLoopbackAddress()) {
                throw new InvalidTargetException("Local stub exception is allowed only for 127.0.0.1 loopback.");
            }
        }
        return addresses;
    }

    private void rejectBlockedHostName(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (BLOCKED_HOSTS.contains(normalized) || normalized.endsWith(".localhost")) {
            throw new InvalidTargetException("Target host '" + host + "' is not allowed.");
        }
        if ("169.254.169.254".equals(normalized)) {
            throw new InvalidTargetException("Cloud metadata endpoints are not allowed.");
        }
    }

    private static List<InetAddress> resolveAddresses(String host) {
        String lookupHost = host;
        if (lookupHost.startsWith("[") && lookupHost.endsWith("]")) {
            lookupHost = lookupHost.substring(1, lookupHost.length() - 1);
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(lookupHost);
        } catch (UnknownHostException ex) {
            throw new InvalidTargetException("Target host could not be resolved: " + host, ex);
        }
        if (addresses.length == 0) {
            throw new InvalidTargetException("Target host could not be resolved: " + host);
        }
        return List.of(addresses);
    }

    public record ResolvedTarget(URI uri, List<InetAddress> addresses) {
    }

    static boolean isUnsafe(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet6Address) {
            // Unique local addresses fc00::/7
            return (bytes[0] & 0xfe) == 0xfc;
        }
        // Carrier-grade NAT 100.64.0.0/10
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        if (first == 100 && second >= 64 && second <= 127) {
            return true;
        }
        // 0.0.0.0/8
        return first == 0;
    }
}
