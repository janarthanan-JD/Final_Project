package com.nidhi.challenge;

import com.nidhi.entropy.EntropyPool;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChallengeEngine {

    private final EntropyPool entropyPool;

    @Value("${challenge.seed.ttl.ms:5000}") private long seedTtlMs;
    @Value("${challenge.response.ttl.ms:500}") private long responseTtlMs;
    @Value("${challenge.max.failures:3}") private int maxFailures;
    @Value("${challenge.bypass.signature:false}") private boolean bypassSignature;

    private final ConcurrentHashMap<String, PendingChallenge> pending = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> deviceCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, KeyPair> deviceKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, AtomicInteger> failures = new ConcurrentHashMap<>();
    private final Set<String> locked = ConcurrentHashMap.newKeySet();

    public ChallengePacket issueChallenge(String deviceId, String txPayload, String clientNonceHex) {
        if (locked.contains(deviceId)) {
            throw new SecurityException("Device locked after repeated failures: " + deviceId);
        }

        // Ensure device has a persistent key pair (not regenerated per challenge)
        KeyPair kp = deviceKeys.computeIfAbsent(deviceId, id -> {
            KeyPair newKp = generateKeyPair();
            log.info("Generated new key pair for device: {}", id);
            return newKp;
        });

        long counter = deviceCounters.merge(deviceId, 1L, Long::sum);

        byte[] clientNonce = null;
        if (clientNonceHex != null && !clientNonceHex.isBlank()) {
            try { 
                clientNonce = HexFormat.of().parseHex(clientNonceHex); 
                log.debug("Client nonce accepted for device {}: {} bytes", deviceId, clientNonce.length);
            }
            catch (Exception e) { 
                log.warn("Invalid client nonce hex format, ignoring: {}", e.getMessage()); 
            }
        }

        // Generate entropy seed
        EntropyPool.EntropyResult entropy = entropyPool.generateSeed(clientNonce);

        // Create signing payload: seed + txHash + counter
        String txHash = sha256Hex(txPayload);
        String signingPayload = entropy.seedHex() + "|" + txHash + "|" + counter;

        // Validate signing payload is well-formed
        if (signingPayload.isEmpty() || signingPayload.length() < 100) {
            throw new SecurityException("Signing payload malformed: too short or empty");
        }

        String txId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();

        // Store the challenge with all necessary data for later verification
        pending.put(txId, new PendingChallenge(txId, deviceId, entropy.seedHex(),
                signingPayload, txPayload, counter, entropy.sourcesActive(),
                entropy.insectCount(), now, now + seedTtlMs));

        // Return DEMO data (private key is for testing only - not secure for production)
        String privateKeyB64 = Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded());
        String publicKeyB64  = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());

        log.info("Challenge issued: txId={} device={} counter={} seed={} payload={}",
                txId, deviceId, counter, entropy.seedHex().substring(0, 8),
                signingPayload.substring(0, Math.min(32, signingPayload.length())));

        return new ChallengePacket(txId, entropy.seedHex(), signingPayload, counter,
                now + seedTtlMs, entropy.sourcesActive(), privateKeyB64, publicKeyB64);
    }

    public VerificationResult verify(String txId, String deviceId, String signatureB64) {
        PendingChallenge p = pending.get(txId);

        if (p == null) {
            recordFailure(deviceId);
            log.warn("Challenge verification failed for txId={}: Challenge not found", txId);
            return VerificationResult.fail("CHALLENGE_EXPIRED",
                    "Challenge not found or expired. Please confirm within 60 seconds.");
        }
        if (!p.deviceId().equals(deviceId)) {
            recordFailure(deviceId);
            log.warn("Challenge verification failed for txId={}: Device mismatch", txId);
            return VerificationResult.fail("DEVICE_MISMATCH", "Challenge issued to different device.");
        }

        long now = System.currentTimeMillis();
        if (now > p.expiresAt()) {
            pending.remove(txId);
            recordFailure(deviceId);
            log.warn("Challenge verification failed for txId={}: TTL expired", txId);
            return VerificationResult.fail("TTL_EXPIRED", "Challenge expired. Seed permanently erased.");
        }

        long responseMs = now - p.issuedAt();
        if (responseMs > responseTtlMs) {
            log.warn("Response time {}ms > inner TTL {}ms — logging only", responseMs, responseTtlMs);
        }

        // Verify the signature
        boolean sigOk = bypassSignature;
        if (!bypassSignature) {
            KeyPair keyPair = deviceKeys.get(deviceId);
            if (keyPair == null) {
                pending.remove(txId);
                recordFailure(deviceId);
                log.error("Challenge verification failed for txId={}: No key pair found for device {}", txId, deviceId);
                return VerificationResult.fail("INVALID_SIGNATURE", 
                        "Signature verification failed: No key pair available. Please restart transaction.");
            }
            
            sigOk = verifySignature(p.signingPayload(), signatureB64, keyPair);
            if (!sigOk) {
                log.info("Challenge verification failed for txId={}: Invalid signature", txId);
            }
        }
        
        if (!sigOk) {
            pending.remove(txId);
            recordFailure(deviceId);
            log.warn("Challenge verification failed for txId={} on device={}: Signature invalid", txId, deviceId);
            return VerificationResult.fail("INVALID_SIGNATURE", 
                    "Signature verification failed. Please ensure your phone is properly secured and network connection is stable. Try again.");
        }
        
        if (bypassSignature) {
            log.warn("[DEV] Signature bypass active — not for production!");
        }

        pending.remove(txId);
        resetFailures(deviceId);

        log.info("Challenge verified: txId={} device={} counter={} responseTime={}ms",
                txId, deviceId, p.counter(), responseMs);

        return VerificationResult.success(txId, p.txPayload(), p.seedHex(),
                p.sourcesActive(), p.insectCount(), responseMs);
    }

    @Scheduled(fixedDelay = 500)
    public void cleanExpired() {
        long now = System.currentTimeMillis();
        int removed = 0;
        for (var entry : pending.entrySet()) {
            if (now > entry.getValue().expiresAt()) {
                pending.remove(entry.getKey());
                removed++;
            }
        }
        if (removed > 0) log.debug("Erased {} expired challenge seeds", removed);
    }

    private void recordFailure(String deviceId) {
        int count = failures.computeIfAbsent(deviceId, id -> new AtomicInteger(0))
                .incrementAndGet();
        if (count >= maxFailures) {
            locked.add(deviceId);
            log.warn("Device {} locked after {} failures", deviceId, count);
        }
    }

    private void resetFailures(String deviceId) {
        failures.getOrDefault(deviceId, new AtomicInteger()).set(0);
    }

    private KeyPair generateKeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
            kpg.initialize(256);
            return kpg.generateKeyPair();
        } catch (Exception e) {
            throw new RuntimeException("EC KeyPair generation failed", e);
        }
    }

    private boolean verifySignature(String payload, String signatureB64, KeyPair kp) {
        if (kp == null) {
            log.error("Signature verification failed: KeyPair is null");
            return false;
        }
        if (payload == null || payload.isEmpty()) {
            log.error("Signature verification failed: Payload is empty");
            return false;
        }
        if (signatureB64 == null || signatureB64.isEmpty()) {
            log.error("Signature verification failed: Signature is empty");
            return false;
        }
        
        try {
            // Decode the signature from Base64
            byte[] signatureBytes = Base64.getDecoder().decode(signatureB64.trim());
            
            // Validate signature is not too short/long for EC256 DER-encoded (typically 70-72 bytes,
            // but can be as short as ~64 bytes when r/s have leading zeros stripped in DER encoding)
            if (signatureBytes.length < 60 || signatureBytes.length > 80) {
                log.error("Signature verification failed: Invalid signature length: {}", signatureBytes.length);
                return false;
            }
            
            // Initialize signature for verification
            Signature sig = Signature.getInstance("SHA256withECDSA");
            sig.initVerify(kp.getPublic());
            
            // Update with payload bytes (ensure UTF-8 encoding)
            sig.update(payload.getBytes(StandardCharsets.UTF_8));
            
            // Verify the signature
            boolean isValid = sig.verify(signatureBytes);
            
            if (!isValid) {
                log.error("Signature verification failed: Signature does not match payload");
                log.debug("Payload: {} (hash: {})", payload, sha256Hex(payload));
            } else {
                log.info("Signature verification successful for payload: {}", payload.substring(0, Math.min(32, payload.length())));
            }
            
            return isValid;
        } catch (IllegalArgumentException e) {
            log.error("Signature verification failed: Invalid Base64 encoding - {}", e.getMessage());
            return false;
        } catch (NoSuchAlgorithmException e) {
            log.error("Signature verification failed: Algorithm not available - {}", e.getMessage());
            return false;
        } catch (Exception e) {
            log.error("Signature verification failed: {} - {}", e.getClass().getSimpleName(), e.getMessage());
            return false;
        }
    }

    private String sha256Hex(String input) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(input.getBytes());
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) { return "hash_err"; }
    }

    public record PendingChallenge(String txId, String deviceId, String seedHex,
            String signingPayload, String txPayload, long counter, String[] sourcesActive,
            int insectCount, long issuedAt, long expiresAt) {}

    public record ChallengePacket(String txId, String seedHex, String signingPayload,
            long counter, long expiresAtMs, String[] sourcesActive,
            String privateKeyBase64,  // DEMO ONLY
            String publicKeyBase64) {}

    public record VerificationResult(boolean success, String txId, String txPayload,
            String errorCode, String errorMessage, String seedHex, String[] sourcesActive,
            int insectCount, long responseTimeMs) {

        static VerificationResult success(String txId, String txPayload, String seedHex,
                String[] sources, int insectCount, long responseMs) {
            return new VerificationResult(true, txId, txPayload, null, null,
                    seedHex, sources, insectCount, responseMs);
        }

        static VerificationResult fail(String code, String msg) {
            return new VerificationResult(false, null, null, code, msg,
                    null, new String[]{}, 0, 0);
        }
    }
}
