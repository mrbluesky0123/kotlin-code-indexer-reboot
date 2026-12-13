package com.company.order.client

import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient

/** 대상 서비스 주소는 @Bean 의 baseUrl(@Value 설정) 에 있다. 호출 지점에는 경로만 있다. */
@Configuration
class WebClientConfig {
    @Bean
    fun pointWebClient(@Value("\${clients.point.url}") url: String): WebClient =
        WebClient.builder().baseUrl(url).build()

    @Bean
    fun gatewayWebClient(builder: WebClient.Builder, @Value("\${clients.gateway.url}") gateway: String): WebClient =
        builder.baseUrl("$gateway/point-api").build()
}

data class PointBalance(val userId: Long, val balance: Long)
data class UsePointRequest(val amount: Long)

@Component
class PointClient(
    @Qualifier("pointWebClient") private val webClient: WebClient,
) {
    /** URI 템플릿 + 가변 인자 */
    fun balance(userId: Long): PointBalance? =
        webClient.get().uri("/api/v1/points/{userId}", userId).retrieve().bodyToMono(PointBalance::class.java).block()

    /** 문자열 템플릿으로 만든 경로 */
    fun use(userId: Long, amount: Long) {
        webClient.post().uri("/api/v1/points/$userId/use").bodyValue(UsePointRequest(amount)).retrieve().toBodilessEntity().block()
    }

    /** UriBuilder 람다 */
    fun ranking(): List<*>? =
        webClient.get().uri { it.path("/api/v1/points/ranking").queryParam("size", 10).build() }
            .retrieve().bodyToMono(List::class.java).block()

    /** 공통 호출 래퍼: 메서드와 경로를 파라미터로 받는다 → 호출자 쪽에서 채워야 한다 */
    fun <T : Any> call(method: HttpMethod, path: String, type: Class<T>): T? =
        webClient.method(method).uri(path).retrieve().bodyToMono(type).block()

    fun history(userId: Long): List<*>? = call(HttpMethod.GET, "/api/v1/points/" + userId + "/history", List::class.java)
}

/** 게이트웨이 경유: 대상 서비스 이름이 주소에 없다 → 경로 suffix 로 매칭해야 한다 */
@Component
class GatewayPointClient(private val gatewayWebClient: WebClient) {
    fun balanceViaGateway(userId: Long): PointBalance? =
        gatewayWebClient.get().uri("/api/v1/points/{userId}", userId).retrieve().bodyToMono(PointBalance::class.java).block()
}
