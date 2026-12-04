package com.example.gateway;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PaymentController {

    private final PaymentService service;
    private final PaymentValidator validator;

    PaymentController(PaymentService service, PaymentValidator validator) {
        this.service = service;
        this.validator = validator;
    }

    @PostMapping("/payments")
    ResponseEntity<Payment> submit(
            @RequestHeader(value = "X-Merchant-Id", required = false) String merchantId,
            @RequestHeader(value = PaymentValidator.REQUEST_KEY_HEADER, required = false) String requestKey,
            @RequestBody PaymentRequest request) {
        requireMerchant(merchantId);
        List<FieldError> errors = validator.validate(request, requestKey);
        if (!errors.isEmpty()) {
            throw new ValidationException(errors);
        }
        PaymentService.Outcome outcome = service.submit(merchantId, requestKey, request);
        // A repeat of a known key returns the existing payment with 200 (FR-005); a new payment is 201, or 202 if the
        // bank's outcome is unknown and the payment is pending (FR-009, ADR-0003).
        HttpStatus status = !outcome.created()
                ? HttpStatus.OK
                : "pending".equals(outcome.payment().status()) ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
        return ResponseEntity.status(status).body(outcome.payment());
    }

    @GetMapping("/payments/{id}")
    Payment retrieve(
            @RequestHeader(value = "X-Merchant-Id", required = false) String merchantId, @PathVariable String id) {
        requireMerchant(merchantId);
        return parseId(id).flatMap(uuid -> service.find(merchantId, uuid)).orElseThrow(PaymentNotFoundException::new);
    }

    private static void requireMerchant(String merchantId) {
        if (merchantId == null || merchantId.isBlank()) {
            throw new MissingMerchantException();
        }
    }

    private static Optional<UUID> parseId(String id) {
        try {
            return Optional.of(UUID.fromString(id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
