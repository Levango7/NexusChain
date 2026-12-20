package org.nexus.gateway.controller;

import org.nexus.gateway.MerchantService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * First-party console credential check.
 *
 * <p>The Explorer BFF is the only intended caller: ApiKeyInterceptor has
 * already validated the key and its verified-merchant state, and this endpoint
 * only confirms the user-supplied API secret matches the stored hash. The BFF
 * then signs the actual gateway read with the server-side request-signing key,
 * so merchant secrets never have to be shipped to the browser's request
 * signer.</p>
 */
@RestController
@RequestMapping("/api/v1/auth/merchant")
public class MerchantCredentialController {

    private final MerchantService merchantService;

    public MerchantCredentialController(MerchantService merchantService) {
        this.merchantService = merchantService;
    }

    @PostMapping("/verify")
    public ResponseEntity<Void> verify(
            @RequestHeader("X-NexusChain-ApiKey") String apiKey,
            @RequestBody(required = false) Map<String, String> body) {
        String secret = body == null ? null : body.get("apiSecret");
        if (!merchantService.verifyApiSecret(apiKey, secret)) {
            return ResponseEntity.status(401).build();
        }
        return ResponseEntity.noContent().build();
    }
}
