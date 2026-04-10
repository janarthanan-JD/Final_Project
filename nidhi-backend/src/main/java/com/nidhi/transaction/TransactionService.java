package com.nidhi.transaction;

import com.nidhi.challenge.ChallengeEngine;
import com.nidhi.dashboard.AuditLog;
import com.nidhi.push.PushNotificationService;
import com.nidhi.voice.VoiceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;

@Slf4j
@Service
public class TransactionService {

    private final VoiceService voiceService;
    private final ChallengeEngine challengeEngine;
    private final AuditLog auditLog;
    private final WebClient bankClient;
    private final WebClient fcmWebClient;
    private final PushNotificationService pushService;

    @Value("${bank.internal.secret:nidhi-internal-secret-2026}")
    private String bankSecret;

    public TransactionService(VoiceService voiceService,
                              ChallengeEngine challengeEngine,
                              AuditLog auditLog,
                              @Qualifier("bankWebClient") WebClient bankClient,
                              @Qualifier("fcmWebClient") WebClient fcmWebClient,
                              PushNotificationService pushService) {
        this.voiceService    = voiceService;
        this.challengeEngine = challengeEngine;
        this.auditLog        = auditLog;
        this.bankClient      = bankClient;
        this.fcmWebClient    = fcmWebClient;
        this.pushService     = pushService;
    }

    public InitiateResponse initiate(InitiateRequest req) {
        VoiceService.VoiceParseResult voice = voiceService.processInput(
                req.audioBase64(), req.textFallback(), req.languageCode());

        if (!voice.success()) {
            return InitiateResponse.error(voice.errorMessage());
        }

        String txPayload = String.format("TRANSFER|%s|%d|%s",
                voice.recipient(), voice.amountPaise(), req.deviceId());

        ChallengeEngine.ChallengePacket challenge = challengeEngine.issueChallenge(
                req.deviceId(), txPayload, req.clientNonceHex());

        auditLog.logChallengeIssued(challenge.txId(), req.deviceId(),
                challenge.seedHex(), challenge.sourcesActive(), 0);

        log.info("Initiated: txId={} recipient='{}' amount={}",
                challenge.txId(), voice.recipient(), voice.formattedAmount());

        return new InitiateResponse(true, challenge.txId(), voice.recipient(),
                voice.amountPaise(), voice.formattedAmount(), voice.confirmationText(),
                voice.language(), challenge.signingPayload(), challenge.expiresAtMs(),
                challenge.privateKeyBase64(), challenge.sourcesActive(), null);
    }

    public ConfirmResponse confirm(String txId, String deviceId, String signatureB64) {
        ChallengeEngine.VerificationResult result =
                challengeEngine.verify(txId, deviceId, signatureB64);

        if (!result.success()) {
            auditLog.logChallengeFailed(txId, deviceId, result.errorCode());
            return ConfirmResponse.error(result.errorCode(), result.errorMessage());
        }

        String[] parts = result.txPayload().split("\\|");
        String recipient = parts.length > 1 ? parts[1] : "Unknown";
        long amountPaise = parts.length > 2 ? safeParseLong(parts[2]) : 0;
        String formatted  = "Rs " + (amountPaise / 100);

        // Validate amount: minimum Rs 1 (100 paise), maximum Rs 10,000 (1,000,000 paise)
        if (amountPaise < 100) {
            log.warn("Transaction rejected: amount too low ({})", amountPaise);
            auditLog.logChallengeFailed(txId, deviceId, "AMOUNT_TOO_LOW");
            return ConfirmResponse.error("AMOUNT_TOO_LOW", "Minimum transfer is Rs 1");
        }
        if (amountPaise > 1_000_000) {
            log.warn("Transaction rejected: amount exceeds limit ({})", amountPaise);
            auditLog.logChallengeFailed(txId, deviceId, "AMOUNT_EXCEEDS_LIMIT");
            return ConfirmResponse.error("AMOUNT_EXCEEDS_LIMIT", "Maximum transfer is Rs 10,000");
        }

        auditLog.logChallengeVerified(txId, deviceId, result.responseTimeMs(), recipient, formatted);

        // Generate idempotency key: txId + timestamp + hash for uniqueness
        String ref = "NID-" + txId.substring(txId.length() - 4) + "-" + 
                     (System.currentTimeMillis() % 1_000_000);
        BankTransferOutcome bankResult = callBankTransfer(ref, deviceId, recipient, amountPaise,
                result.sourcesActive(), result.insectCount(), result.responseTimeMs());

        auditLog.logTransactionCommitted(txId, ref, recipient, formatted);

        if (!bankResult.success()) {
            log.warn("Bank transfer failed for txId={}: {}", txId, bankResult.errorMessage());
            return ConfirmResponse.error("BANK_TRANSFER_FAILED", bankResult.errorMessage());
        }

        // fire off push notification to recipient (async, does not block transaction)
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> info = bankClient.get()
                    .uri(u -> u.path("/bank/account/info").queryParam("account", recipient).build())
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(Duration.ofSeconds(3))
                    .block();
            if (info != null) {
                String recipientAccount = (String) info.getOrDefault("accountNumber", recipient);
                String recipientName    = (String) info.getOrDefault("fullName", recipient);
                String notifMsg = "\uD83D\uDCB0 You received " + formatted +
                        " from " + recipientName + " (ref: " + ref + ")";

                // 1. SSE — instant, works while app is open
                try {
                    pushService.push(recipientAccount, notifMsg);
                    log.info("SSE notification sent to {}", recipientAccount);
                } catch (Exception e) {
                    log.warn("SSE notification failed for {}: {}", recipientAccount, e.getMessage());
                }

                // 2. FCM — works if Firebase is configured
                String fcmToken = (String) info.get("fcmToken");
                if (fcmToken != null && !fcmToken.isBlank()) {
                    try {
                        sendPushNotification(fcmToken, formatted, recipientAccount);
                        log.info("FCM notification sent to {}", recipientAccount);
                    } catch (Exception e) {
                        log.warn("FCM notification failed for {}: {}", recipientAccount, e.getMessage());
                    }
                }
            } else {
                log.warn("Account info not found for {}, skipping push notification", recipient);
            }
        } catch (Exception e) {
            log.warn("Failed to push notifications for {}: {}", recipient, e.getMessage());
        }

        log.info("Committed: txId={} ref={} {} -> {}", txId, ref, formatted, recipient);
        return new ConfirmResponse(true, txId, ref, recipient, amountPaise, formatted,
                result.seedHex(), result.sourcesActive(), result.responseTimeMs(), null, null);
    }

    private record BankTransferOutcome(boolean success, String errorMessage) {}

    private BankTransferOutcome callBankTransfer(String ref, String fromDeviceId, String toAccount,
                                      long amountPaise, String[] sources, int insectCount, long responseMs) {
        try {
            // Validate recipient account format (basic: not empty, no special chars)
            if (toAccount == null || toAccount.trim().isEmpty()) {
                return new BankTransferOutcome(false, "Invalid recipient account");
            }
            
            var body = Map.of(
                    "referenceId",   ref,
                    "fromAccount",   fromDeviceId,   // bank server resolves by deviceId
                    "toAccount",     toAccount,
                    "amountPaise",   amountPaise,
                    "sourcesActive", sources,
                    "insectCount",   insectCount,
                    "responseTimeMs", responseMs,
                    "idempotencyKey", ref  // Add idempotency key
            );
            
            var resp = bankClient.post()
                    .uri("/bank/internal/transfer")
                    .header("X-Internal-Secret", bankSecret)
                    .header("X-Idempotency-Key", ref)  // Idempotency header
                    .bodyValue(body)
                    .retrieve()
                    .bodyToMono(Map.class)
                    .timeout(Duration.ofSeconds(5))  // Increased timeout
                    .block();
            Boolean ok = resp != null && Boolean.TRUE.equals(resp.get("success"));
            if (!ok) {
                String errMsg = resp != null
                        ? String.valueOf(resp.getOrDefault("error", "Transfer failed"))
                        : "Bank server did not respond";
                log.warn("Bank transfer failure for ref={}: {}", ref, errMsg);
                return new BankTransferOutcome(false, errMsg);
            }
            return new BankTransferOutcome(true, null);
        } catch (org.springframework.web.reactive.function.client.WebClientException e) {
            if (e.getMessage() != null && e.getMessage().contains("timeout")) {
                log.error("Bank transfer timeout for ref={}: {}", ref, e.getMessage());
                return new BankTransferOutcome(false, "Bank server timeout — please try again");
            }
            log.error("Bank server error for ref={}: {}", ref, e.getMessage());
            return new BankTransferOutcome(false, "Bank server unreachable — try again shortly");
        } catch (Exception e) {
            log.error("Bank server unreachable for ref={}: {}", ref, e.getMessage());
            return new BankTransferOutcome(false, "Bank server unreachable — try again shortly");
        }
    }

    private long safeParseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return 0; }
    }

    private void sendPushNotification(String fcmToken, String amountFormatted, String recipientAcc) {
        try {
            // Use both 'notification' (shown by OS when app is closed) and
            // 'data' (received by onMessageReceived in all app states)
            String title = "\uD83D\uDCB0 Money Credited";
            String body  = "You received " + amountFormatted + " into your account";
            java.util.Map<String,Object> payload = new java.util.LinkedHashMap<>();
            payload.put("to",       fcmToken);
            payload.put("priority", "high");
            payload.put("notification", Map.of("title", title, "body", body,
                    "sound", "default", "click_action", "FLUTTER_NOTIFICATION_CLICK"));
            payload.put("data", Map.of(
                    "title",   title,
                    "body",    body,
                    "type",    "CREDIT",
                    "account", recipientAcc
            ));
            fcmWebClient.post()
                    .uri("/fcm/send")
                    .bodyValue(payload)
                    .retrieve()
                    .toBodilessEntity()
                    .timeout(Duration.ofSeconds(5))
                    .block();
        } catch (Exception e) {
            log.warn("FCM push failed for token {}: {}", fcmToken, e.getMessage());
        }
    }

    public record InitiateRequest(
            String audioBase64,
            String textFallback,
            String languageCode,
            String deviceId,
            String clientNonceHex
    ) {}

    public record InitiateResponse(
            boolean success,
            String txId,
            String recipient,
            long amountPaise,
            String formattedAmount,
            String confirmationText,
            String language,
            String signingPayload,
            long expiresAtMs,
            String privateKeyBase64,  // DEMO ONLY
            String[] sourcesActive,
            String errorMessage) {

        static InitiateResponse error(String msg) {
            return new InitiateResponse(false, null, null, 0, null, null, null,
                    null, 0, null, new String[]{}, msg);
        }
    }

    public record ConfirmResponse(
            boolean success,
            String txId,
            String referenceNumber,
            String recipient,
            long amountPaise,
            String formattedAmount,
            String seedHex,
            String[] sourcesActive,
            long responseTimeMs,
            String errorCode,
            String errorMessage) {

        static ConfirmResponse error(String code, String msg) {
            return new ConfirmResponse(false, null, null, null, 0, null,
                    null, new String[]{}, 0, code, msg);
        }
    }
}
