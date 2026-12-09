package com.supplychain.productservice.blockchain;

import com.supplychain.productservice.entity.BlockchainOutbox;
import com.supplychain.productservice.repository.BlockchainOutboxRepository;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BlockchainOutboxProcessorTest {
    private static final String HASH = "0x" + "a".repeat(64);
    private final UUID id = UUID.randomUUID();
    private BlockchainOutboxRepository outbox;
    private BlockchainService blockchain;
    private BlockchainOutboxProcessor processor;
    private TrackingTransactions transactions;

    @BeforeEach
    void setUp() {
        outbox = mock(BlockchainOutboxRepository.class);
        blockchain = mock(BlockchainService.class);
        transactions = new TrackingTransactions();
        processor = new BlockchainOutboxProcessor(outbox, blockchain, new SimpleMeterRegistry(), transactions);
        ReflectionTestUtils.setField(processor, "deliveryAuthorized", true);
        BlockchainOutbox row = new BlockchainOutbox(UUID.randomUUID(), "P001", "b".repeat(64));
        ReflectionTestUtils.setField(row, "id", id);
        when(blockchain.isBlockchainEnabled()).thenReturn(true);
        when(outbox.lockNextPending(anyInt())).thenReturn(List.of(row), List.of());
        when(outbox.claim(eq(id), any(), anyInt())).thenReturn(1);
        when(outbox.recordReceiptEvidence(eq(id), any(), anyString(), anyLong())).thenReturn(1);
        when(outbox.completeClaim(eq(id), any())).thenReturn(1);
        when(outbox.confirmMatchingFingerprint(eq(id), anyLong(), anyString())).thenReturn(1);
    }

    @Test
    void deliveryGateBlocksEverySubmission() throws Exception {
        ReflectionTestUtils.setField(processor, "deliveryAuthorized", false);
        processor.processPending();
        verifyNoInteractions(blockchain);
        verify(outbox, never()).lockNextPending(anyInt());
        verify(outbox).quarantineExpiredClaims(10);
    }

    @Test
    void submissionRunsOutsideDatabaseTransactionAndCompletionIsAtomic() throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenAnswer(call -> {
            assertThat(transactions.active).isFalse();
            return receipt("0x1", HASH, "0x2a");
        });
        doAnswer(call -> {
            assertThat(transactions.active).isTrue();
            return 1;
        }).when(outbox).confirmMatchingFingerprint(id, 42L, HASH);
        processor.processPending();
        verify(outbox).completeClaim(eq(id), any(UUID.class));
        verify(outbox).confirmMatchingFingerprint(id, 42L, HASH);
        verify(outbox, never()).requireReconciliation(any(), any(), anyString());
    }

    @Test
    void uncertainSendIsQuarantinedWithoutRetry() throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenThrow(new IOException("lost reply"));
        processor.processPending();
        processor.processPending();
        verify(blockchain, times(1)).registerProductOnChain(anyString(), anyString());
        verify(outbox).requireReconciliation(eq(id), any(), contains("outcome unknown"));
        verify(outbox, never()).deferUnattemptedClaim(any(), any(), anyInt(), anyInt());
    }

    @Test
    void missingReceiptIsAnUncertainOutcome() throws Exception {
        processor.processPending();
        verify(outbox).requireReconciliation(eq(id), any(), contains("receipt"));
        verify(outbox, never()).completeClaim(any(), any());
    }

    @ParameterizedTest
    @MethodSource("invalidReceipts")
    void malformedOrFailedReceiptCannotConfirm(TransactionReceipt receipt) throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenReturn(receipt);
        processor.processPending();
        verify(outbox).requireReconciliation(eq(id), any(), contains("receipt"));
        verify(outbox, never()).completeClaim(any(), any());
    }

    static Stream<TransactionReceipt> invalidReceipts() {
        return Stream.of(receipt("0x0", HASH, "0x2a"), receipt("0x1", "0xabc", "0x2a"),
                receipt("0x1", HASH, null), receipt("0x1", HASH, "0x8000000000000000"),
                receipt(null, HASH, "0x2a"));
    }

    @Test
    void staleOwnerCannotUpdateFingerprint() throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenReturn(receipt("0x1", HASH, "0x2a"));
        when(outbox.completeClaim(eq(id), any())).thenReturn(0);
        processor.processPending();
        verify(outbox, never()).confirmMatchingFingerprint(any(), anyLong(), anyString());
        verify(outbox).requireReconciliation(eq(id), any(), contains("ownership expired"));
    }

    @Test
    void obsoleteReceiptOwnerCannotAttemptCompletion() throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenReturn(receipt("0x1", HASH, "0x2a"));
        when(outbox.recordReceiptEvidence(eq(id), any(), anyString(), anyLong())).thenReturn(0);
        processor.processPending();
        verify(outbox, never()).completeClaim(any(), any());
        verify(outbox, never()).confirmMatchingFingerprint(any(), anyLong(), anyString());
    }

    @Test
    void missingFingerprintRollsBackSentAndQuarantinesKnownReceipt() throws Exception {
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenReturn(receipt("0x1", HASH, "0x2a"));
        when(outbox.confirmMatchingFingerprint(eq(id), anyLong(), anyString())).thenReturn(0);
        processor.processPending();
        assertThat(transactions.rollbacks).isEqualTo(1);
        verify(outbox).requireReconciliation(eq(id), any(), contains(HASH));
    }

    @Test
    void onlyCircuitDenialBeforeInvocationIsDeferred() throws Exception {
        var breaker = CircuitBreaker.ofDefaults("test");
        when(blockchain.registerProductOnChain(anyString(), anyString()))
                .thenThrow(CallNotPermittedException.createCallNotPermittedException(breaker));
        processor.processPending();
        verify(outbox).deferUnattemptedClaim(eq(id), any(), eq(5), eq(60));
        verify(outbox, never()).requireReconciliation(any(), any(), anyString());
    }

    @Test
    void cycleNeverClaimsBeyondConfiguredBatch() throws Exception {
        ReflectionTestUtils.setField(processor, "batchSize", 1);
        when(blockchain.registerProductOnChain(anyString(), anyString())).thenReturn(receipt("0x1", HASH, "0x2a"));
        processor.processPending();
        verify(outbox, times(1)).lockNextPending(5);
        verify(blockchain, times(1)).registerProductOnChain(anyString(), anyString());
    }

    private static TransactionReceipt receipt(String status, String hash, String block) {
        TransactionReceipt receipt = new TransactionReceipt();
        receipt.setStatus(status);
        receipt.setTransactionHash(hash);
        receipt.setBlockNumber(block);
        return receipt;
    }

    private static final class TrackingTransactions implements PlatformTransactionManager {
        boolean active;
        int rollbacks;
        @Override public TransactionStatus getTransaction(TransactionDefinition definition) {
            assertThat(active).isFalse();
            active = true;
            return new SimpleTransactionStatus();
        }
        @Override public void commit(TransactionStatus status) { active = false; }
        @Override public void rollback(TransactionStatus status) { active = false; rollbacks++; }
    }
}
