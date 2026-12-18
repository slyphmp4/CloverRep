package com.slyph.cloverrep.managers;

import com.slyph.cloverrep.CloverRepPlugin;
import com.slyph.cloverrep.config.ConfigManager;
import com.slyph.cloverrep.storage.MySQLReputationStorage;
import com.slyph.cloverrep.storage.YamlReputationStorage;
import com.slyph.cloverrep.storage.ReputationDataSource;
import com.slyph.cloverrep.storage.StorageException;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReputationManagerTest {
    @TempDir Path directory;
    private ReputationDataSource storage;
    private ReputationManager manager;
    private Player voter;
    private Player target;
    private UUID targetId;

    @BeforeEach
    void setUp() {
        CloverRepPlugin plugin = mock(CloverRepPlugin.class);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        storage = mock(ReputationDataSource.class);
        when(storage.saveData()).thenReturn(true);
        manager = new ReputationManager(plugin, storage, null);
        voter = player("Voter");
        target = player("Target");
        targetId = target.getUniqueId();
    }

    @AfterEach void tearDown() { manager.shutdown(); }

    private Player player(String name) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn(name);
        return player;
    }

    @Test
    void coldPlaceholderDoesNotBlockAndCoalescesConcurrentLoads() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(storage.getReputation(targetId)).thenAnswer(invocation -> {
            assertEquals("CloverRep-storage", Thread.currentThread().getName());
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return 23;
        });
        try {
            assertEquals(0, manager.getReputation(targetId));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int index = 0; index < 100; index++) {
                assertEquals(0, manager.getReputation(targetId));
            }
        } finally {
            release.countDown();
        }
        manager.saveAllData().get(3, TimeUnit.SECONDS);
        assertEquals(23, manager.getReputation(targetId));
        verify(storage, times(1)).getReputation(targetId);
    }

    @Test
    void failedReadDoesNotPoisonTheCacheWithZeroOrHammerTheDatabase() throws Exception {
        when(storage.getReputation(targetId)).thenThrow(new StorageException("unavailable", null));
        assertEquals(0, manager.getReputation(targetId));
        manager.saveAllData().get(3, TimeUnit.SECONDS);
        for (int index = 0; index < 100; index++) manager.getReputation(targetId);
        assertEquals(0, manager.getReputationCacheSize());
        verify(storage, times(1)).getReputation(targetId);
    }

    @Test
    void voteResultCarriesExactCommittedScoreAndRunsOffTheCallerThread() throws Exception {
        when(storage.applyVote(voter.getUniqueId(), targetId, 1)).thenAnswer(invocation -> {
            assertEquals("CloverRep-storage", Thread.currentThread().getName());
            return 7;
        });
        var result = manager.addReputation(voter, target, 1, false).get(3, TimeUnit.SECONDS);
        assertEquals(ReputationManager.VoteChangeStatus.APPLIED, result.status());
        assertEquals(7, result.reputation());
        assertEquals(7, manager.getReputation(targetId));
        assertTrue(manager.hasPendingChanges());
    }

    @Test
    void backupIsNotReportedSuccessfulWhenFlushFails() throws Exception {
        manager.loadPlayer(target).get(3, TimeUnit.SECONDS);
        when(storage.saveData()).thenReturn(false);
        assertFalse(manager.createBackup().get(3, TimeUnit.SECONDS).success());
        assertTrue(manager.hasPendingChanges());
        verify(storage, never()).createBackup(any());
        when(storage.saveData()).thenReturn(true);
    }

    @Test
    void failedIdentityWriteIsRetried() throws Exception {
        doThrow(new StorageException("unavailable", null)).doNothing().when(storage).upsertPlayerIdentity(targetId, "Target");
        assertThrows(Exception.class, () -> manager.loadPlayer(target).get(3, TimeUnit.SECONDS));
        manager.loadPlayer(target).get(3, TimeUnit.SECONDS);
        verify(storage, times(2)).upsertPlayerIdentity(targetId, "Target");
    }

    @Test
    void onlyConfirmedVotesAreCachedAndBypassStillWorks() throws Exception {
        UUID id = voter.getUniqueId();
        when(storage.applyVote(id, targetId, 1))
                .thenThrow(new StorageException("offline", null)).thenReturn(1);
        when(storage.adjustReputation(targetId, -1)).thenReturn(0);
        assertEquals(ReputationManager.VoteChangeStatus.FAILED,
                manager.addReputation(voter, target, 1, false).get(3, TimeUnit.SECONDS).status());
        var first = manager.addReputation(voter, target, 1, false);
        var duplicate = manager.addReputation(voter, target, -1, false);
        assertEquals(ReputationManager.VoteChangeStatus.APPLIED, first.get(3, TimeUnit.SECONDS).status());
        assertEquals(ReputationManager.VoteChangeStatus.ALREADY_VOTED, duplicate.get(3, TimeUnit.SECONDS).status());
        for (int i = 0; i < 50; i++) {
            assertEquals(ReputationManager.VoteChangeStatus.ALREADY_VOTED,
                    manager.addReputation(voter, target, -1, false).get(3, TimeUnit.SECONDS).status());
        }
        assertEquals(ReputationManager.VoteChangeStatus.APPLIED,
                manager.addReputation(voter, target, -1, true).get(3, TimeUnit.SECONDS).status());
        verify(storage, times(2)).applyVote(id, targetId, 1);
        verify(storage, never()).applyVote(id, targetId, -1);
        verify(storage).adjustReputation(targetId, -1);
    }

    @Test
    void failedMysqlStartupRequiresExplicitConsentBeforeUsingAnotherHistory() {
        var plugin = mock(CloverRepPlugin.class);
        var config = mock(ConfigManager.class);
        when(plugin.getConfigManager()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(config.getStorageType()).thenReturn("mysql");
        try (var bukkit = mockStatic(Bukkit.class);
             var sql = mockConstruction(MySQLReputationStorage.class);
             var local = mockConstruction(YamlReputationStorage.class)) {
            assertThrows(StorageException.class, () -> new ReputationManager(plugin));
            verify(sql.constructed().getFirst()).close();
            assertTrue(local.constructed().isEmpty());

            when(config.allowLocalFallback()).thenReturn(true);
            var fallback = new ReputationManager(plugin);
            fallback.shutdown();
            assertEquals(1, local.constructed().size());
            verify(local.constructed().getFirst()).close();
        }
    }
}
