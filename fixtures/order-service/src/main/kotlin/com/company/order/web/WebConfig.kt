package com.company.order.web

import com.company.order.error.BusinessException
import com.company.order.error.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.Around
import org.aspectj.lang.annotation.Aspect
import org.aspectj.lang.annotation.Before
import org.aspectj.lang.annotation.Pointcut
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/** 인증 인터셉터: 토큰이 없으면 오류코드를 던진다 → 이 인터셉터가 걸린 API 에서 INVALID_INPUT 이 나야 한다. */
@Component
class AuthInterceptor(private val tokens: TokenVerifier) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val token = request.getHeader("X-Auth") ?: throw BusinessException(ErrorCode.INVALID_INPUT)
        return tokens.verify(token)
    }
}

/** 감사 로그: new 로 등록, /api/v1/orders/{id}/cancel 만 */
class AuditInterceptor : HandlerInterceptor {
    override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) {
        println("audit ${request.requestURI}")
    }
}

@Component
class TokenVerifier { fun verify(token: String): Boolean = token.isNotBlank() }

const val API_PATTERN = "/api/**"

@Configuration
class WebConfig(private val authInterceptor: AuthInterceptor) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(authInterceptor)
            .addPathPatterns(API_PATTERN)
            .excludePathPatterns("/api/v1/orders/health", "/internal/**")
        registry.addInterceptor(AuditInterceptor()).addPathPatterns(listOf("/api/v1/orders/*/cancel"))
    }

    @Bean
    fun traceFilterRegistration(): FilterRegistrationBean<TraceFilter> =
        FilterRegistrationBean<TraceFilter>(TraceFilter()).apply { addUrlPatterns("/api/*") }
}

/** @Component 없이 FilterRegistrationBean 으로 등록되는 필터 (urlPatterns: api 하위) */
class TraceFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        println("trace")
        filterChain.doFilter(request, response)
    }
}

/** @Component 필터: 모든 요청 */
@Component
class RequestIdFilter : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, filterChain: FilterChain) {
        filterChain.doFilter(request, response)
    }
}

@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class LoginCheck

@Aspect
@Component
class LoginCheckAspect(private val tokens: TokenVerifier) {
    /** 어노테이션 포인트컷 (바인딩 형태) */
    @Around("@annotation(loginCheck)")
    fun check(pjp: ProceedingJoinPoint, loginCheck: LoginCheck): Any? {
        if (!tokens.verify("x")) throw BusinessException(ErrorCode.INVALID_INPUT)
        return pjp.proceed()
    }
}

@Aspect
@Component
class ServiceLogAspect {
    @Pointcut("execution(* com.company.order.app..*Service.*(..))")
    fun serviceLayer() {}

    /** 이름 있는 포인트컷 + 표현식 */
    @Before("serviceLayer() && !@annotation(com.company.order.web.LoginCheck)")
    fun log() { println("service call") }
}

@Component
class OrderCleanupJob(private val tokens: TokenVerifier) {
    @Scheduled(cron = "\${app.cleanup.cron:0 0 * * * *}")
    fun cleanup() { tokens.verify("job") }
}

/** 생성자 init 블록: 생성자는 노드로 만들지 않으므로 여기서 나가는 호출/throw 는 출력에 남으면 안 된다 */
class Money(val amount: Long) {
    init { if (amount < 0) throw BusinessException(ErrorCode.INVALID_INPUT) }
    private val label = format(amount)
    private fun format(a: Long) = "$a won"
}
