package dev.stargenesis.paper;

/** A null digest is a legacy receipt whose original request cannot be established. */
record ProtocolRelayReceipt(long expiresAtMillis, ProtocolRelayRequestDigest requestDigest) {
    ProtocolRelayReceipt {
        if (expiresAtMillis < 0) throw new IllegalArgumentException("Invalid protocol relay receipt expiry");
    }

    static ProtocolRelayReceipt legacy(long expiresAtMillis) {
        return new ProtocolRelayReceipt(expiresAtMillis, null);
    }
}
