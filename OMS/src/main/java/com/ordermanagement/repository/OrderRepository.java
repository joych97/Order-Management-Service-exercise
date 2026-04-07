package com.ordermanagement.repository;

import com.ordermanagement.entity.Order;
import com.ordermanagement.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {

    /**
     * Returns only non-deleted orders for a customer (the @Where clause on the
     * entity handles the deleted_at filter automatically).
     */
    List<Order> findByCustomerId(Long customerId);

    /**
     * Pessimistic write lock: used by the finalization worker so that only one
     * thread can finalize a given order at a time. Any competing thread blocks
     * until the lock is released, preventing double-finalization.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT o FROM Order o WHERE o.id = :id")
    Optional<Order> findByIdWithPessimisticLock(@Param("id") Long id);

    /**
     * Finds orders stuck in PENDING — useful for a retry/recovery job.
     */
    @Query("SELECT o FROM Order o WHERE o.status = :status")
    List<Order> findByStatus(@Param("status") OrderStatus status);

    /**
     * Direct UPDATE to avoid loading the entity when we only need to flip status.
     * Note: bypasses optimistic locking version increment intentionally for
     * manual status transitions by operators (SHIPPED, CANCELLED, etc.).
     * The finalization worker uses the full entity + pessimistic lock instead.
     */
    @Modifying
    @Query("UPDATE Order o SET o.status = :status, o.version = o.version + 1 WHERE o.id = :id AND o.deletedAt IS NULL")
    int updateStatus(@Param("id") Long id, @Param("status") OrderStatus status);
}
