package com.company.order.domain

import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

@Entity
@Table(name = "orders")
class Order(@Id val id: Long, val userId: Long, val amount: Long, var status: String = "PLACED")

@Entity
@Table(name = "users")
class User(@Id val id: Long, val name: String)

interface OrderRepository : JpaRepository<Order, Long>
interface UserRepository : JpaRepository<User, Long>
