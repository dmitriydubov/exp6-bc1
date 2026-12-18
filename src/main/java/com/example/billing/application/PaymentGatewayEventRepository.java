package com.example.billing.application;

import com.example.billing.domain.PaymentGatewayEvent;

public interface PaymentGatewayEventRepository {

    boolean insertIfAbsent(PaymentGatewayEvent event);
}
