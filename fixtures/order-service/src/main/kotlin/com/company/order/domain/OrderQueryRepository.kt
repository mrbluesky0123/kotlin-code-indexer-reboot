package com.company.order.domain

import com.querydsl.jpa.impl.JPAQueryFactory
import jakarta.persistence.EntityManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.stereotype.Repository

@Configuration
class QuerydslConfig {
    @Bean
    fun jpaQueryFactory(em: EntityManager) = JPAQueryFactory(em)
}

/** QueryDSL 리포지토리: Q클래스를 쓰는 함수 → 그 엔티티 READ, update/delete 를 부르면 WRITE */
@Repository
class OrderQueryRepository(private val queryFactory: JPAQueryFactory) {
    /** 정적 인스턴스 QOrder.order 로 조회 */
    fun findBig(min: Long): List<Order> =
        queryFactory.selectFrom(QOrder.order).where(QOrder.order.amount.gt(min)).fetch()

    /** 별칭 인스턴스 QOrder("o") + 조인 → orders, users 둘 다 READ */
    fun findWithUser(name: String): List<Order> {
        val o = QOrder("o")
        val u = QUser.user
        return queryFactory.selectFrom(o).join(u).on(o.userId.eq(u.id)).where(u.name.eq(name)).fetch()
    }

    /** update → orders WRITE */
    fun cancelAll(userId: Long): Long =
        queryFactory.update(QOrder.order).set(QOrder.order.status, "CANCELED").where(QOrder.order.userId.eq(userId)).execute()
}
