package com.cryptopilot.ai.repository;

import com.cryptopilot.ai.entity.AiMessage;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * The messages of the conversations. A question changes status only through the conditional updates below, so the
 * answer, the failure and the 60-second sweep cannot overwrite each other: whichever reaches a PENDING question first
 * decides it.
 */
public interface AiMessageRepository extends Repository<AiMessage, UUID> {

    @Transactional(readOnly = true)
    Optional<AiMessage> findById(UUID messageId);

    @Transactional(readOnly = true)
    Page<AiMessage> findByConversationIdOrderByCreatedAtDesc(UUID conversationId, Pageable page);

    /**
     * The completed turns of a conversation stored before an instant, newest first: the history sent with a question
     * (TECHNICAL_DESIGN 7.14 step 2). A failed question and the pending ones are not part of it. The turns are in the
     * order of the questions, each answer right after its own, so an answer that arrived late, after a later question
     * was answered, still follows its question; an answer stored without its question keeps its own time.
     */
    @Transactional(readOnly = true)
    @Query("""
            select m from AiMessage m
            left join AiMessage q on q.id = m.questionId
            where m.conversationId = :conversationId
              and m.createdAt < :before
              and m.status = com.cryptopilot.ai.model.enums.MessageStatus.COMPLETED
            order by coalesce(q.createdAt, m.createdAt) desc,
                     case when m.senderRole = com.cryptopilot.ai.model.enums.SenderRole.ASSISTANT then 0 else 1 end,
                     m.createdAt desc""")
    List<AiMessage> completedBefore(
            @Param("conversationId") UUID conversationId, @Param("before") Instant before, Pageable page);

    /**
     * What counts against the Trader's quota of today since {@code from} (BR-50, D-61): the questions, pending or
     * completed, never failed, deleted conversations included, and the performance reviews written or being written
     * (D-169 (5)); a review read back from the cache is no row and costs nothing.
     */
    @Transactional(readOnly = true)
    @Query(value = """
                    select (select count(*) from ai_message m
                            join ai_conversation c on c.conversation_id = m.conversation_id
                            where c.user_id = :userId
                              and m.sender_role = 'USER'
                              and m.message_status in ('PENDING', 'COMPLETED')
                              and m.created_at >= :from)
                         + (select count(*) from ai_performance_review r
                            where r.user_id = :userId
                              and r.review_status in ('PENDING', 'COMPLETED')
                              and r.created_at >= :from)""", nativeQuery = true)
    long countQuotaUsesSince(@Param("userId") UUID userId, @Param("from") Instant from);

    /** Moves a question from PENDING to {@code status}; 0 when it was already decided. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
                    update ai_message set message_status = :status, updated_at = :at, version = version + 1
                    where message_id = :id and message_status = 'PENDING'""", nativeQuery = true)
    int decide(@Param("id") UUID questionId, @Param("status") String status, @Param("at") Instant at);

    /**
     * Fails every question still pending since before {@code cutoff} (SRS 3.9.1: after 60 seconds the message becomes
     * FAILED) and returns each one with its conversation and Trader, to push the outcome. A statement that returns
     * rows, so it runs as a query, inside the caller's read-write transaction.
     */
    @Query(value = """
                    update ai_message m set message_status = 'FAILED', updated_at = :at, version = m.version + 1
                    from ai_conversation c
                    where c.conversation_id = m.conversation_id
                      and m.message_status = 'PENDING'
                      and m.created_at < :cutoff
                    returning m.message_id, m.conversation_id, c.user_id""", nativeQuery = true)
    List<Object[]> failPendingBefore(@Param("cutoff") Instant cutoff, @Param("at") Instant at);

    AiMessage save(AiMessage message);
}
