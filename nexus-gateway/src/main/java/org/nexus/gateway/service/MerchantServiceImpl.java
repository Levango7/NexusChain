package org.nexus.gateway.service;

import org.nexus.gateway.MerchantService;
import org.nexus.gateway.model.Merchant;
import org.nexus.gateway.repository.MerchantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

@Service
public class MerchantServiceImpl implements MerchantService {

    private static final Logger log = LoggerFactory.getLogger(MerchantServiceImpl.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final MerchantRepository merchantRepository;

    public MerchantServiceImpl(MerchantRepository merchantRepository) {
        this.merchantRepository = merchantRepository;
    }

    @Override
    @Transactional
    public Merchant register(String merchantName, String email, String settlementAddress) {
        Merchant merchant = new Merchant();
        merchant.setMerchantCode("M" + UUID.randomUUID().toString().substring(0, 12).toUpperCase());
        merchant.setMerchantName(merchantName);
        merchant.setEmail(email);
        merchant.setSettlementAddress(settlementAddress);
        merchant.setVerificationStatus(Merchant.VerificationStatus.PENDING);

        Merchant saved = merchantRepository.save(merchant);
        log.info("Merchant registered: code={}, name={}", saved.getMerchantCode(), merchantName);
        return saved;
    }

    @Override
    @Transactional
    public Merchant verify(Long merchantId, Merchant.VerificationStatus status) {
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new IllegalArgumentException("Merchant not found: " + merchantId));
        merchant.setVerificationStatus(status);
        Merchant saved = merchantRepository.save(merchant);
        log.info("Merchant verified: id={}, status={}", merchantId, status);
        return saved;
    }

    @Override
    @Transactional
    public ApiKeyPair generateApiKey(Long merchantId) {
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new IllegalArgumentException("Merchant not found: " + merchantId));

        String apiKey = "cpk_" + UUID.randomUUID().toString().replace("-", "");
        String secret = generateSecret();

        Merchant.ApiKey key = new Merchant.ApiKey();
        key.setMerchant(merchant);
        key.setApiKey(apiKey);
        key.setSecretHash(hashSecret(secret));
        key.setActive(true);
        merchant.getApiKeys().add(key);
        merchantRepository.save(merchant);

        log.info("API key generated for merchant: id={}", merchantId);
        return new ApiKeyPair(apiKey, secret);
    }

    @Override
    @Transactional
    public void revokeApiKey(Long merchantId, String apiKey) {
        Merchant merchant = merchantRepository.findById(merchantId)
                .orElseThrow(() -> new IllegalArgumentException("Merchant not found: " + merchantId));
        merchant.getApiKeys().stream()
                .filter(k -> k.getApiKey().equals(apiKey))
                .findFirst()
                .ifPresent(k -> {
                    k.setActive(false);
                    merchantRepository.save(merchant);
                });
        // P1（2026-09-17 修复）：原实现把 apiKey 明文写入日志 —— 日志聚合/归档
        // 系统一旦被读取，等于泄露可用凭据（吊销日志同样包含可关联的 key 值）。
        // 改用 LogSanitizer.maskKey 完全脱敏，仅保留长度用于排查。
        log.info("API key revoked: merchantId={}, apiKey={}",
                merchantId, org.nexus.gateway.util.LogSanitizer.maskKey(apiKey));
    }

    @Override
    public Optional<Merchant> findByApiKey(String apiKey) {
        return merchantRepository.findByActiveApiKey(apiKey);
    }

    @Override
    @Transactional(readOnly = true)
    public boolean verifyApiSecret(String apiKey, String secret) {
        if (apiKey == null || apiKey.isBlank() || secret == null || secret.isEmpty()) {
            return false;
        }
        Optional<Merchant> merchant = merchantRepository.findByActiveApiKey(apiKey);
        if (merchant.isEmpty()) {
            return false;
        }
        String actualHash = hashSecret(secret);
        return merchant.get().getApiKeys().stream()
                .filter(k -> k.isActive() && apiKey.equals(k.getApiKey()))
                .anyMatch(k -> k.getSecretHash() != null
                        && MessageDigest.isEqual(
                        k.getSecretHash().getBytes(StandardCharsets.UTF_8),
                        actualHash.getBytes(StandardCharsets.UTF_8)));
    }

    @Override
    public Optional<Merchant> findById(Long merchantId) {
        return merchantRepository.findById(merchantId);
    }

    private String generateSecret() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String hashSecret(String secret) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(secret.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (java.security.GeneralSecurityException | java.io.UnsupportedEncodingException e) {
            throw new RuntimeException("Failed to hash secret", e);
        }
    }
}
