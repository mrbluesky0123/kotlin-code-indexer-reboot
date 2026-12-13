package com.company.order.domain

import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/** 부모 클래스에 선언된 프로퍼티 (실제 프로젝트에서 흔한 BaseEntity 패턴) */
@MappedSuperclass
abstract class Auditable {
    var createdBy: String = "system"
    val isSystem: Boolean
        get() = createdBy == "system"
}

@Entity
@Table(name = "orders")
class Order(@Id val id: Long, val userId: Long, val amount: Long, var status: String = "PLACED") : Auditable()

@Entity
@Table(name = "users")
class User(@Id val id: Long, val name: String)

interface OrderRepository : JpaRepository<Order, Long>
interface UserRepository : JpaRepository<User, Long>
