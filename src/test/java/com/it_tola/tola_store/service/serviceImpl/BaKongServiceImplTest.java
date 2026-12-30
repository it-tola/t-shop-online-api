package com.it_tola.tola_store.service.serviceImpl;

import com.it_tola.tola_store.Repository.OrderItemDetailRepository;
import com.it_tola.tola_store.Repository.OrderRepository;
import com.it_tola.tola_store.Repository.PaymentRepository;
import com.it_tola.tola_store.Repository.ProductRepository;
import com.it_tola.tola_store.common.entity.Order;
import com.it_tola.tola_store.common.entity.Payment;
import com.it_tola.tola_store.common.entity.User;
import com.it_tola.tola_store.common.enums.PaymentStatus;
import com.it_tola.tola_store.config.BaKongConfig;
import com.it_tola.tola_store.service.AddToCartService;
import com.it_tola.tola_store.service.BarCodeService;
import com.it_tola.tola_store.util.GenerateCodeNumber;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BaKongServiceImplTest {

    @Mock private BaKongConfig config;
    @Mock private PaymentRepository paymentRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private ProductRepository productRepository;
    @Mock private GenerateCodeNumber generateCodeNumber;
    @Mock private OrderItemDetailRepository orderItemDetailRepository;
    @Mock private AddToCartService addToCartService;
    @Mock private BarCodeService barCodeService;
    @Mock private RestTemplate restTemplate;

    @InjectMocks
    private BaKongServiceImpl baKongService;

    private UUID orderId;
    private User user;
    private Order order;
    private Payment payment;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(baKongService, "restTemplate", restTemplate);

        orderId = UUID.randomUUID();
        user = User.builder().id(UUID.randomUUID()).build();
        order = Order.builder().id(orderId).user(user).build();
        payment = Payment.builder()
                .id(UUID.randomUUID())
                .order(order)
                .bakongMd5("md5-test-123")
                .status(PaymentStatus.PENDING)
                .build();
    }

    @Test
    @DisplayName("checkPayment returns PAID without calling Bakong when already PAID")
    void checkPayment_whenAlreadyPaid_skipsExternalCall() {
        payment.setStatus(PaymentStatus.PAID);
        when(paymentRepository.findByBakongMd5("md5-test-123")).thenReturn(Optional.of(payment));

        Map<String, Object> result = baKongService.checkPayment("md5-test-123");

        assertThat(result.get("responseCode")).isEqualTo(0);
        assertThat(result.get("paymentStatus")).isEqualTo("PAID");
        verifyNoInteractions(restTemplate);
        verify(barCodeService, never()).fulfillOrder(any());
    }

    @Test
    @DisplayName("checkPayment handles Bakong 503 cleanly without marking PAID or deducting stock")
    void checkPayment_whenBakongReturns503_returnsRetryableAndKeepsPending() {
        when(paymentRepository.findByBakongMd5("md5-test-123")).thenReturn(Optional.of(payment));
        when(config.getAccessToken()).thenReturn("token");

        HttpServerErrorException serviceUnavailable = HttpServerErrorException.create(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Service Temporarily Unavailable",
                HttpHeaders.EMPTY,
                "{\"responseCode\":1,\"responseMessage\":\"Service is currently unavailable.\",\"errorCode\":20,\"data\":null}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8
        );
        when(restTemplate.exchange(
                anyString(),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)
        )).thenThrow(serviceUnavailable);

        Map<String, Object> result = baKongService.checkPayment("md5-test-123");

        assertThat(result.get("responseCode")).isEqualTo(1);
        assertThat(result.get("httpStatus")).isEqualTo(503);
        assertThat(result.get("paymentStatus")).isEqualTo("PENDING");
        assertThat(result.get("retryable")).isEqualTo(true);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PENDING);
        verify(paymentRepository, never()).save(any());
        verify(barCodeService, never()).fulfillOrder(any());
    }

    @Test
    @DisplayName("checkPayment marks PAID, clears cart, and fulfills order once when Bakong succeeds")
    void checkPayment_whenBakongApproves_marksPaidAndFulfillsOnce() {
        when(paymentRepository.findByBakongMd5("md5-test-123")).thenReturn(Optional.of(payment));
        when(config.getAccessToken()).thenReturn("token");

        Map<String, Object> bakongBody = Map.of(
                "responseCode", 0,
                "responseMessage", "Success",
                "data", Map.of("hash", "tx-hash-1")
        );
        when(restTemplate.exchange(
                anyString(),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                any(ParameterizedTypeReference.class)
        )).thenReturn(ResponseEntity.ok(bakongBody));

        Map<String, Object> result = baKongService.checkPayment("md5-test-123");

        assertThat(result.get("responseCode")).isEqualTo(0);
        assertThat(result.get("paymentStatus")).isEqualTo("PAID");
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(payment.getPaidAt()).isNotNull();
        verify(paymentRepository).save(payment);
        verify(addToCartService).clearActiveCartItems(user);
        verify(barCodeService, times(1)).fulfillOrder(orderId);
    }

    @Test
    @DisplayName("checkPayment returns error when payment md5 is not found")
    void checkPayment_whenNotFound_returnsError() {
        when(paymentRepository.findByBakongMd5("missing")).thenReturn(Optional.empty());

        Map<String, Object> result = baKongService.checkPayment("missing");

        assertThat(result.get("responseCode")).isEqualTo(1);
        assertThat(result.get("error")).isEqualTo("Payment not found");
        verifyNoInteractions(restTemplate);
    }
}
