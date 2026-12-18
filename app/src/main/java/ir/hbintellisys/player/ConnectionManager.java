package ir.hbintellisys.player;

import java.net.URI;

/** Transport selection only; no Android, playback, cache or OTA dependencies. */
final class ConnectionManager {
    enum Result { OK, UNAVAILABLE, REJECTED }
    interface Probe { Result check(String origin); }
    private final String primary;
    private final String fallback;
    private volatile String active;
    private volatile String rejected;
    private int primaryFailures, primaryRecovery;
    private long nextRecovery;
    private static final long RECOVERY_MS = 60_000L;

    ConnectionManager(String site) {
        if (!"aftab".equals(site) && !"setareh".equals(site))
            throw new IllegalArgumentException("Invalid site");
        primary = "https://" + site + ".display.hbintellisys.ir";
        fallback = "https://" + site + "-tail.display.hbintellisys.ir";
    }

    String primary() { return primary; }
    String fallback() { return fallback; }
    String active() { return active; }
    boolean isRejected() { return rejected != null; }
    boolean isAllowedOrigin(String url) {
        return sameOrigin(primary, url) || sameOrigin(fallback, url);
    }
    static boolean sameOrigin(String origin, String value) {
        try {
            URI a = URI.create(origin), b = URI.create(value);
            int ap = a.getPort() == -1 ? 443 : a.getPort();
            int bp = b.getPort() == -1 ? 443 : b.getPort();
            return "https".equalsIgnoreCase(a.getScheme())
                && "https".equalsIgnoreCase(b.getScheme())
                && a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                && b.getRawUserInfo() == null && ap == bp;
        } catch (Exception e) { return false; }
    }

    synchronized void reject(String origin) {
        if (!primary.equals(origin) && !fallback.equals(origin)) return;
        active = null;
        rejected = origin;
        primaryFailures = primaryRecovery = 0;
    }

    private boolean accept(String origin, Result r) {
        if (r == Result.REJECTED) reject(origin);
        if (r != Result.OK) return false;
        active = origin;
        rejected = null;
        return true;
    }

    // Only the single health executor calls tick; a resource denial may call reject.
    synchronized void tick(Probe probe, long now) {
        if (rejected != null) {
            String origin = rejected;
            accept(origin, probe.check(origin));
            return; // A refusal is not an excuse to try another route.
        }
        if (fallback.equals(active)) {
            Result f = probe.check(fallback);
            if (f == Result.REJECTED) { reject(fallback); return; }
            if (f != Result.OK) {
                active = null; primaryRecovery = 0;
                if (accept(primary, probe.check(primary))) primaryFailures = 0;
                return;
            }
            if (now >= nextRecovery) {
                nextRecovery = now + RECOVERY_MS;
                Result p = probe.check(primary);
                if (p == Result.REJECTED) { reject(primary); return; }
                primaryRecovery = p == Result.OK ? primaryRecovery + 1 : 0;
                if (primaryRecovery >= 3) {
                    active = primary; primaryFailures = primaryRecovery = 0;
                }
            }
            return;
        }
        Result p = probe.check(primary);
        if (accept(primary, p)) {
            primaryFailures = primaryRecovery = 0;
            return;
        }
        if (isRejected()) return;
        active = null;
        primaryFailures = Math.min(3, primaryFailures + 1);
        if (primaryFailures >= 3 && accept(fallback, probe.check(fallback))) {
            primaryRecovery = 0; nextRecovery = now + RECOVERY_MS;
        }
    }

    /** Only map same-site display reads. Never forward a user-supplied origin. */
    String requestUrl(String logical, String origin) {
        if (!sameOrigin(primary, logical) ||
            (!primary.equals(origin) && !fallback.equals(origin)))
            throw new IllegalArgumentException("Untrusted origin");
        URI u = URI.create(logical);
        String path = u.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        return origin + path + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
    }
}
