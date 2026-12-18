package com.slyph.cloverrep.storage;

import com.slyph.cloverrep.CloverRepPlugin;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class YamlReputationStorage implements ReputationDataSource {
    private static final int DATA_VERSION = 3;
    private static final DateTimeFormatter BACKUP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final CloverRepPlugin plugin;
    private final File file;
    private final FileConfiguration config;
    private volatile boolean available = true;
    private final Cache<UUID, Set<UUID>> votersCache = Caffeine.newBuilder().maximumSize(10_000)
            .expireAfterAccess(Duration.ofMinutes(15)).build();

    public YamlReputationStorage(CloverRepPlugin plugin) {
        this.plugin = plugin;

        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists()) {
            dataFolder.mkdirs();
        }

        this.file = new File(dataFolder, "reputation.yml");
        if (!file.exists()) {
            try {
                plugin.saveResource("reputation.yml", false);
            } catch (IllegalArgumentException exception) {
                try {
                    file.createNewFile();
                } catch (IOException ioException) {
                    plugin.getLogger().severe("Failed to create reputation.yml");
                }
            }
        }

        YamlConfiguration loaded = new YamlConfiguration();
        try {
            loaded.load(file);
        } catch (IOException | InvalidConfigurationException exception) {
            throw new StorageException("Cannot read reputation.yml; the original file has been preserved.", exception);
        }
        this.config = loaded;
        migrateIfNeeded();
    }

    @Override
    public synchronized int getReputation(UUID playerId) {
        if (playerId == null) {
            return 0;
        }
        return config.getInt(playerReputationPath(playerId), 0);
    }

    @Override
    public synchronized void setReputation(UUID playerId, int reputation) {
        if (playerId == null) {
            return;
        }
        config.set(playerReputationPath(playerId), reputation);
    }

    @Override
    public synchronized boolean hasVoted(UUID voterId, UUID targetId) {
        if (voterId == null || targetId == null) {
            return false;
        }
        return getVotersInternal(voterId).contains(targetId);
    }

    @Override
    public synchronized void addVoter(UUID voterId, UUID targetId) {
        if (voterId == null || targetId == null) {
            return;
        }

        Set<UUID> voters = getVotersInternal(voterId);
        voters.add(targetId);
        config.set(votesPath(voterId), toStringList(voters));
    }

    @Override
    public synchronized Set<UUID> getVoters(UUID voterId) {
        if (voterId == null) {
            return new LinkedHashSet<>();
        }
        return new LinkedHashSet<>(getVotersInternal(voterId));
    }

    @Override
    public synchronized void upsertPlayerIdentity(UUID playerId, String playerName) {
        if (playerId == null || playerName == null || playerName.isBlank()) {
            return;
        }

        String sanitizedName = trimPlayerName(playerName);
        String previousName = config.getString(playerNamePath(playerId), "");
        if (!previousName.isBlank() && !previousName.equalsIgnoreCase(sanitizedName)
                && playerId.toString().equals(config.getString(nameIndexPath(previousName)))) {
            config.set(nameIndexPath(previousName), null);
        }
        config.set(playerNamePath(playerId), sanitizedName);
        config.set(nameIndexPath(sanitizedName), playerId.toString());
    }

    @Override
    public synchronized UUID findUuidByName(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return null;
        }

        String normalized = normalizeName(playerName);
        String uuidText = config.getString("names." + normalized, "");
        UUID direct = parseUuid(uuidText);
        if (direct != null) {
            return direct;
        }

        ConfigurationSection playersSection = config.getConfigurationSection("players");
        if (playersSection == null) {
            return null;
        }

        for (String key : playersSection.getKeys(false)) {
            UUID uuid = parseUuid(key);
            if (uuid == null) {
                continue;
            }

            String storedName = config.getString("players." + key + ".name", "");
            if (storedName != null && normalizeName(storedName).equals(normalized)) {
                config.set(nameIndexPath(storedName), uuid.toString());
                return uuid;
            }
        }

        return null;
    }

    @Override
    public synchronized String findNameByUuid(UUID playerId) {
        if (playerId == null) {
            return "";
        }
        return config.getString(playerNamePath(playerId), "");
    }

    @Override
    public synchronized Integer applyVote(UUID voterId, UUID targetId, int amount) {
        if (voterId == null || targetId == null || voterId.equals(targetId) || (amount != 1 && amount != -1)) {
            return null;
        }

        Set<UUID> voters = getVotersInternal(voterId);
        if (voters.contains(targetId)) {
            return null;
        }

        int updated;
        try {
            updated = Math.addExact(getReputation(targetId), amount);
        } catch (ArithmeticException exception) {
            return null;
        }
        voters.add(targetId);
        config.set(votesPath(voterId), toStringList(voters));
        config.set(playerReputationPath(targetId), updated);
        return updated;
    }

    @Override
    public synchronized Integer adjustReputation(UUID playerId, int amount) {
        if (playerId == null) {
            return null;
        }

        int updated;
        try {
            updated = Math.addExact(getReputation(playerId), amount);
        } catch (ArithmeticException exception) {
            return null;
        }
        config.set(playerReputationPath(playerId), updated);
        return updated;
    }

    @Override
    public synchronized String getBackendName() {
        return "local";
    }

    @Override
    public synchronized boolean saveData() {
        try {
            safeSave();
            available = true;
            return true;
        } catch (IOException exception) {
            available = false;
            plugin.getLogger().severe("Failed to save reputation.yml: " + exception.getMessage());
            return false;
        }
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public synchronized StorageBackupResult createBackup(File backupDirectory) {
        if (backupDirectory == null) {
            return StorageBackupResult.failure("Backup directory is not defined.");
        }

        if (!backupDirectory.exists() && !backupDirectory.mkdirs()) {
            return StorageBackupResult.failure("Could not create backup directory.");
        }

        try {
            if (!saveData()) {
                return StorageBackupResult.failure("Could not save current reputation data.");
            }
            String timestamp = LocalDateTime.now().format(BACKUP_FORMAT);
            File backupFile = Files.createTempFile(backupDirectory.toPath(), "reputation-local-" + timestamp + "-", ".yml").toFile();
            Files.copy(file.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return StorageBackupResult.success(backupFile.getName());
        } catch (IOException exception) {
            return StorageBackupResult.failure(exception.getMessage());
        }
    }

    private synchronized void migrateIfNeeded() {
        int version = config.getInt("meta.data-version", 0);
        if ((config.contains("meta.data-version") && !config.isInt("meta.data-version"))
                || version < 0 || version > DATA_VERSION || "mysql".equals(config.getString("meta.storage"))) {
            throw new StorageException("Unsupported reputation.yml format. The original file has been preserved.", null);
        }
        if (version == DATA_VERSION) {
            if (!isNormalizedStructure()) {
                throw new StorageException("Invalid reputation.yml data. Check players, names and votes before restarting.", null);
            }
            return;
        }
        // Never reinterpret a malformed section as an empty legacy table.
        for (String section : List.of("players", "reputations", "votes")) {
            if (config.contains(section) && !config.isConfigurationSection(section)) {
                throw new StorageException("Invalid legacy reputation.yml section: " + section, null);
            }
        }

        Map<UUID, Integer> reputations = new LinkedHashMap<>();
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, Set<UUID>> votes = new LinkedHashMap<>();

        readPlayersSection(reputations, names, votes);
        readLegacyReputationsSection(reputations, names);
        readVotesSection(votes, names);

        try {
            Files.copy(file.toPath(), Files.createTempFile(file.toPath().getParent(), "reputation-pre-migration-", ".bak"),
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            throw new StorageException("Cannot back up reputation.yml before migration; migration was cancelled.", exception);
        }

        config.set("players", null);
        config.set("names", null);
        config.set("reputations", null);
        config.set("votes", null);
        config.createSection("players");
        config.createSection("names");
        config.createSection("votes");

        for (UUID playerId : names.keySet()) {
            reputations.putIfAbsent(playerId, 0);
        }

        for (Map.Entry<UUID, Integer> entry : reputations.entrySet()) {
            UUID playerId = entry.getKey();
            config.set(playerReputationPath(playerId), entry.getValue());
            String playerName = names.get(playerId);
            if (playerName != null && !playerName.isBlank()) {
                String sanitizedName = trimPlayerName(playerName);
                config.set(playerNamePath(playerId), sanitizedName);
                config.set(nameIndexPath(sanitizedName), playerId.toString());
            }
        }

        for (Map.Entry<UUID, Set<UUID>> entry : votes.entrySet()) {
            config.set(votesPath(entry.getKey()), toStringList(entry.getValue()));
        }

        config.set("meta.data-version", DATA_VERSION);
        if (!saveData()) {
            throw new StorageException("Could not save migrated reputation.yml. Check the pre-migration backup.", null);
        }
    }

    private void readPlayersSection(Map<UUID, Integer> reputations, Map<UUID, String> names, Map<UUID, Set<UUID>> votes) {
        ConfigurationSection playersSection = config.getConfigurationSection("players");
        if (playersSection == null) {
            return;
        }

        for (String key : playersSection.getKeys(false)) {
            UUID playerId = parseUuid(key);
            if (playerId != null) {
                int reputation = config.getInt("players." + key + ".reputation", 0);
                reputations.put(playerId, reputation);

                String playerName = config.getString("players." + key + ".name", "");
                if (playerName != null && !playerName.isBlank()) {
                    names.put(playerId, trimPlayerName(playerName));
                }

                List<String> legacyVotes = config.getStringList("players." + key + ".voters");
                if (!legacyVotes.isEmpty()) {
                    Set<UUID> targets = votes.computeIfAbsent(playerId, ignored -> new LinkedHashSet<>());
                    for (String target : legacyVotes) {
                        UUID targetId = parseUuid(target);
                        if (targetId != null) {
                            targets.add(targetId);
                        } else {
                            UUID resolvedTarget = resolveUuidByName(target);
                            if (resolvedTarget != null) {
                                targets.add(resolvedTarget);
                                names.putIfAbsent(resolvedTarget, trimPlayerName(target));
                            }
                        }
                    }
                }
                continue;
            }

            UUID resolved = resolveUuidByName(key);
            if (resolved == null) {
                continue;
            }

            int reputation = config.getInt("players." + key + ".reputation", 0);
            reputations.put(resolved, reputation);
            names.putIfAbsent(resolved, trimPlayerName(key));

            List<String> legacyVotes = config.getStringList("players." + key + ".voters");
            if (!legacyVotes.isEmpty()) {
                Set<UUID> targets = votes.computeIfAbsent(resolved, ignored -> new LinkedHashSet<>());
                for (String target : legacyVotes) {
                    UUID targetId = parseUuid(target);
                    if (targetId != null) {
                        targets.add(targetId);
                    } else {
                        UUID resolvedTarget = resolveUuidByName(target);
                        if (resolvedTarget != null) {
                            targets.add(resolvedTarget);
                            names.putIfAbsent(resolvedTarget, trimPlayerName(target));
                        }
                    }
                }
            }
        }
    }

    private void readLegacyReputationsSection(Map<UUID, Integer> reputations, Map<UUID, String> names) {
        ConfigurationSection reputationsSection = config.getConfigurationSection("reputations");
        if (reputationsSection == null) {
            return;
        }

        for (String key : reputationsSection.getKeys(false)) {
            UUID playerId = parseUuid(key);
            if (playerId == null) {
                playerId = resolveUuidByName(key);
                if (playerId != null) {
                    names.putIfAbsent(playerId, trimPlayerName(key));
                }
            }

            if (playerId == null) {
                continue;
            }

            reputations.putIfAbsent(playerId, reputationsSection.getInt(key, 0));
        }
    }

    private void readVotesSection(Map<UUID, Set<UUID>> votes, Map<UUID, String> names) {
        ConfigurationSection votesSection = config.getConfigurationSection("votes");
        if (votesSection == null) {
            return;
        }

        for (String key : votesSection.getKeys(false)) {
            UUID voterId = parseUuid(key);
            if (voterId == null) {
                voterId = resolveUuidByName(key);
                if (voterId != null) {
                    names.putIfAbsent(voterId, trimPlayerName(key));
                }
            }

            if (voterId == null) {
                continue;
            }

            Set<UUID> targets = votes.computeIfAbsent(voterId, ignored -> new LinkedHashSet<>());
            List<String> rawTargets = votesSection.getStringList(key);
            for (String rawTarget : rawTargets) {
                UUID targetId = parseUuid(rawTarget);
                if (targetId == null) {
                    targetId = resolveUuidByName(rawTarget);
                    if (targetId != null) {
                        names.putIfAbsent(targetId, trimPlayerName(rawTarget));
                    }
                }

                if (targetId != null) {
                    targets.add(targetId);
                }
            }
        }
    }

    private Set<UUID> getVotersInternal(UUID voterId) {
        return votersCache.get(voterId, this::loadVoters);
    }

    private Set<UUID> loadVoters(UUID voterId) {
        List<String> votersList = config.getStringList(votesPath(voterId));
        Set<UUID> result = new LinkedHashSet<>();
        for (String voter : votersList) {
            UUID targetId = parseUuid(voter);
            if (targetId != null) {
                result.add(targetId);
            }
        }
        return result;
    }

    private List<String> toStringList(Set<UUID> values) {
        List<String> result = new ArrayList<>();
        for (UUID value : values) {
            result.add(value.toString());
        }
        return result;
    }

    private void safeSave() throws IOException {
        File tempFile = new File(file.getParentFile(), file.getName() + ".tmp");
        File backupFile = new File(file.getParentFile(), file.getName() + ".bak");

        config.save(tempFile);

        Path target = file.toPath();
        Path temp = tempFile.toPath();

        if (Files.exists(target)) {
            Files.copy(target, backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }

        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private boolean isNormalizedStructure() {
        if (!config.isConfigurationSection("players")) {
            return false;
        }
        if (!config.isConfigurationSection("names")) {
            return false;
        }
        if (!config.isConfigurationSection("votes")) {
            return false;
        }

        ConfigurationSection playersSection = config.getConfigurationSection("players");
        if (playersSection != null) {
            for (String key : playersSection.getKeys(false)) {
                ConfigurationSection player = playersSection.getConfigurationSection(key);
                if (!canonicalUuid(key) || player == null
                        || (player.contains("reputation") && !player.isInt("reputation"))) {
                    return false;
                }
            }
        }

        ConfigurationSection votesSection = config.getConfigurationSection("votes");
        if (votesSection != null) {
            for (String key : votesSection.getKeys(false)) {
                List<?> targets = votesSection.getList(key);
                if (!canonicalUuid(key) || targets == null) {
                    return false;
                }
                for (Object target : targets) {
                    if (!(target instanceof String uuid) || !canonicalUuid(uuid)) {
                        return false;
                    }
                }
            }
        }

        return true;
    }

    private boolean canonicalUuid(String value) {
        UUID id = parseUuid(value);
        return id != null && id.toString().equals(value);
    }

    private UUID resolveUuidByName(String playerName) {
        if (playerName == null || playerName.isBlank()) {
            return null;
        }

        Player online = Bukkit.getPlayerExact(playerName);
        if (online == null) {
            for (Player player : Bukkit.getOnlinePlayers()) {
                if (player.getName().equalsIgnoreCase(playerName)) {
                    online = player;
                    break;
                }
            }
        }

        if (online != null) {
            return online.getUniqueId();
        }

        OfflinePlayer offlinePlayer = Bukkit.getOfflinePlayer(playerName);
        return offlinePlayer.getUniqueId();
    }

    private String playerReputationPath(UUID playerId) {
        return "players." + playerId + ".reputation";
    }

    private String playerNamePath(UUID playerId) {
        return "players." + playerId + ".name";
    }

    private String nameIndexPath(String playerName) {
        return "names." + normalizeName(playerName);
    }

    private String votesPath(UUID voterId) {
        return "votes." + voterId;
    }

    private String normalizeName(String value) {
        if (value == null) {
            return "";
        }
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private String trimPlayerName(String playerName) {
        String trimmed = playerName == null ? "" : playerName.trim();
        if (trimmed.length() > 16) {
            return trimmed.substring(0, 16);
        }
        return trimmed;
    }

    private UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
