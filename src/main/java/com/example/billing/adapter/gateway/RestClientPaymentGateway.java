package com.example.billing.adapter.gateway;

import com.example.billing.application.PaymentGatewayPort;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP adapter for the external payment gateway built on {@link RestClient} and JDK {@link HttpClient}.
 */
public class RestClientPaymentGateway implements PaymentGatewayPort {

    private static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    record ChargePayload(String merchantReference, String amount, String currency, String description) {
    }

    record RefundPayload(String chargeId, String merchantReference, String amount) {
    }

    private final RestClient client;
    private final GatewayResponseParser parser;

    public RestClientPaymentGateway(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        this(buildRestClient(baseUrl, connectTimeout, readTimeout), JsonMapper.builder().build());
    }

    public RestClientPaymentGateway(RestClient client, JsonMapper jsonMapper) {
        this.client = client;
        this.parser = new GatewayResponseParser(jsonMapper);
    }

    private static RestClient buildRestClient(String baseUrl, Duration connectTimeout, Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    @Override
    public ChargeGatewayOutcome charge(ChargeGatewayRequest request) {
        ChargePayload payload = new ChargePayload(
                request.merchantReference(),
                request.amount().toString(),
                request.currency(),
                request.description()
        );
        try {
            return client.post()
                    .uri("/v1/charges")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(IDEMPOTENCY_HEADER, request.merchantReference())
                    .body(payload)
                    .exchange((req, res) -> parser.parseChargePost(
                            res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return ChargeGatewayOutcome.transientError();
        }
    }

    @Override
    public RefundGatewayOutcome refund(RefundGatewayRequest request) {
        RefundPayload payload = new RefundPayload(
                request.chargeId(),
                request.merchantReference(),
                request.amount().toString()
        );
        try {
            return client.post()
                    .uri("/v1/refunds")
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(IDEMPOTENCY_HEADER, request.merchantReference())
                    .body(payload)
                    .exchange((req, res) -> parser.parseRefundPost(
                            res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return RefundGatewayOutcome.transientError();
        }
    }

    @Override
    public ChargeStatusOutcome getChargeStatus(String merchantReference) {
        try {
            return client.get()
                    .uri("/v1/charges?merchantReference={merchantReference}", merchantReference)
                    .exchange((req, res) -> parser.parseChargeGet(
                            res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
    }

    @Override
    public RefundStatusOutcome getRefundStatus(String merchantReference) {
        try {
            return client.get()
                    .uri("/v1/refunds?merchantReference={merchantReference}", merchantReference)
                    .exchange((req, res) -> parser.parseRefundGet(
                            res.getStatusCode().value(), res.getBody().readAllBytes()));
        } catch (RestClientException ex) {
            return new RefundStatusOutcome(RefundStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
    }
}
