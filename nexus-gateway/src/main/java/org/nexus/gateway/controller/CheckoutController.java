package org.nexus.gateway.controller;

import org.nexus.gateway.OrderService;
import org.nexus.gateway.model.PaymentOrder;
import org.nexus.gateway.qr.QrCodeService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * Checkout API for the cashier (checkout.html) frontend page.
 * Provides order info, payment QR code and payment status polling endpoints.
 */
@RestController
@RequestMapping("/api/v1/checkout")
public class CheckoutController {

    private final OrderService orderService;
    private final QrCodeService qrCodeService;

    public CheckoutController(OrderService orderService, QrCodeService qrCodeService) {
        this.orderService = orderService;
        this.qrCodeService = qrCodeService;
    }

    /**
     * Get order info by checkout token (used by cashier page on load).
     */
    @GetMapping("/info")
    public ResponseEntity<Map<String, Object>> getInfo(@RequestParam String token) {
        return orderService.findByCheckoutToken(token)
                .map(order -> {
                    Map<String, Object> info = new HashMap<>();
                    info.put("id", order.getId());
                    info.put("orderNo", order.getOrderNo());
                    info.put("amount", order.getAmount());
                    info.put("tokenSymbol", order.getTokenSymbol());
                    info.put("description", order.getDescription());
                    info.put("payeeAddress", order.getPayeeAddress());
                    info.put("status", order.getStatus().name());
                    info.put("expiresAt", order.getExpiresAt() != null ? order.getExpiresAt().toString() : null);
                    return ResponseEntity.ok(info);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * Generate the payment QR code for the cashier page.
     *
     * <p>生成放在服务端，收银台不再依赖第三方 JS 二维码库，也不需要把 qrCodeToken
     * 暴露给浏览器——二维码内容由后端直接用订单的 qrCodeToken 组装。</p>
     */
    @GetMapping("/qr")
    public ResponseEntity<Map<String, Object>> getQrCode(@RequestParam String token) {
        return orderService.findByCheckoutToken(token)
                .map(order -> {
                    String qrContent = qrCodeService.generatePaymentQrCode(order.getId());
                    if (qrContent == null) {
                        return ResponseEntity.notFound().<Map<String, Object>>build();
                    }
                    Map<String, Object> body = new HashMap<>();
                    body.put("qrContent", qrContent);
                    body.put("qrImage", qrCodeService.generateQrCodeImage(qrContent, 300));
                    return ResponseEntity.ok(body);
                })
                .orElse(ResponseEntity.notFound().build());
    }

    /**
     * Poll payment status by checkout token (used by cashier page for auto-refresh).
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus(@RequestParam String token) {
        return orderService.findByCheckoutToken(token)
                .map(order -> {
                    Map<String, Object> status = new HashMap<>();
                    status.put("orderNo", order.getOrderNo());
                    status.put("status", order.getStatus().name());
                    status.put("chainTxHash", order.getChainTxHash());
                    status.put("paidAt", order.getPaidAt() != null ? order.getPaidAt().toString() : null);
                    return ResponseEntity.ok(status);
                })
                .orElse(ResponseEntity.notFound().build());
    }
}
