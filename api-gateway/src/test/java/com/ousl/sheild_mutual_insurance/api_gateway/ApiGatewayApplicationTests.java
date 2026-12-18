package com.ousl.sheild_mutual_insurance.api_gateway;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(
    useMainMethod = SpringBootTest.UseMainMethod.ALWAYS,
    properties = "eureka.client.enabled=false"
)
class ApiGatewayApplicationTests {

    @Test
    void contextLoads() {
    }
}