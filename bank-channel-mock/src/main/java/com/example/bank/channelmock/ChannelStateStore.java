package com.example.bank.channelmock;

import com.example.bank.channelmock.ChannelDtos.Stored;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 模拟渠道业务幂等存储：按 channelRequestNo 唯一保存受理结果（状态、渠道结果号、金额、币种、掩码、经济字段摘要），
 * 可选持久化到仓库外状态文件（写临时文件后原子替换），进程重启后可查历史结果；同号同内容返回原结果、同号异内容 409。
 * 与请求级 nonce 缓存（仅内存、短窗）分离：nonce 缓存失效不会导致重复受理/重复结果。
 */
@Component
public class ChannelStateStore {

    private final ObjectMapper mapper = new ObjectMapper();
    private final String stateFile;
    private final Map<String, Stored> store = new LinkedHashMap<>();

    public ChannelStateStore(@Value("${bank.channel.state-file:}") String stateFile) {
        this.stateFile = stateFile == null ? "" : stateFile.trim();
        load();
    }

    private synchronized void load() {
        if (stateFile.isEmpty() || !Files.exists(Path.of(stateFile))) {
            return;
        }
        try {
            Map<String, Stored> loaded = mapper.readValue(Files.readAllBytes(Path.of(stateFile)), new TypeReference<LinkedHashMap<String, Stored>>() { });
            store.putAll(loaded);
        } catch (Exception e) {
            throw new ChannelException(503, "CHANNEL_STATE_CORRUPT", "渠道状态文件不可读", false);
        }
    }

    private void persist() {
        if (stateFile.isEmpty()) {
            return;
        }
        try {
            Path target = Path.of(stateFile);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp-" + java.util.UUID.randomUUID());
            Files.write(tmp, mapper.writeValueAsBytes(store));
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            throw new ChannelException(503, "CHANNEL_STATE_PERSIST_FAILED", "渠道状态持久化失败（不确认受理，请按原号查单）", true);
        }
    }

    public synchronized Stored process(String channelRequestNo, String digest, Supplier<Stored> creator) {
        Stored existing = store.get(channelRequestNo);
        if (existing != null) {
            if (!existing.digest().equals(digest)) {
                throw new ChannelException(409, "CHANNEL_IDEMPOTENCY_CONFLICT", "同一渠道请求号已受理不同内容", false);
            }
            return existing;
        }
        Stored created = creator.get();
        store.put(channelRequestNo, created);
        try {
            persist();
        } catch (RuntimeException e) {
            store.remove(channelRequestNo);
            throw e;
        }
        return created;
    }

    public synchronized Stored find(String channelRequestNo) {
        return store.get(channelRequestNo);
    }

    public synchronized int size() {
        return store.size();
    }
}
