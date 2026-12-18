package com.slyph.cloverrep.config;

import com.slyph.cloverrep.CloverRepPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ConfigManagerTest {
    @TempDir Path directory;
    private CloverRepPlugin plugin;
    private Path config;
    private Path messages;

    @BeforeEach
    void prepare() throws Exception {
        plugin = mock(CloverRepPlugin.class);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        config = directory.resolve("config.yml");
        messages = directory.resolve("messages.yml");
        Files.writeString(config, "storage: {type: mysql}\nmysql: {allow-public-key-retrieval: true}\n");
        Files.writeString(messages, "messages: {success: [original]}\n");
    }

    @Test
    void fallbackIsExplicitAndOldConnectionSettingsRemainEffective() throws Exception {
        ConfigManager manager = new ConfigManager(plugin);
        assertFalse(manager.allowLocalFallback());
        assertTrue(manager.getMySQLAllowPublicKeyRetrieval());
        Files.writeString(config, "storage: {type: mysql, fallback-to-local: true}\n");
        manager.reload();
        assertTrue(manager.allowLocalFallback());
        assertFalse(manager.getMySQLAllowPublicKeyRetrieval());
    }

    @Test
    void rejectedReloadKeepsBothFilesAndDoesNotExposeCredentials() throws Exception {
        ConfigManager manager = new ConfigManager(plugin);
        Files.writeString(config, "storage: {type: local}\n");
        Files.writeString(messages, "messages: [\n");
        assertThrows(IllegalArgumentException.class, manager::reload);
        assertEquals("mysql", manager.getStorageType());
        assertEquals("original", manager.getSuccessMessage());
        Files.writeString(messages, "messages: {success: [updated]}\n");
        String broken = "mysql: {password: [secret-value\n";
        Files.writeString(config, broken);
        var failure = assertThrows(IllegalArgumentException.class, manager::reload);
        assertFalse(failure.toString().contains("secret-value"));
        assertEquals(broken, Files.readString(config));
        assertEquals("original", manager.getSuccessMessage());
    }

    @Test
    void unknownBackendOrTlsModeCannotSilentlySelectWeakerDefaults() throws Exception {
        Files.writeString(config, "storage: {type: myslq}\n");
        assertThrows(IllegalArgumentException.class, () -> new ConfigManager(plugin));
        Files.writeString(config, "storage: {type: mysql}\nmysql: {ssl-mode: VERFIY_CA}\n");
        assertThrows(IllegalArgumentException.class, () -> new ConfigManager(plugin));
    }
}
