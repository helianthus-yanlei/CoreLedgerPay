package com.example.bank.crypto;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A05-R1/R2 受保护外部密钥装载（目录在仓库之外，部署方以文件权限保护；测试用运行时临时目录，结束清理）：
 * 文件命名见各方法。P0 修复：密钥版本不可覆盖——rotate 先完整发布新版本（签名/加密/数据密钥、对端可信公钥）再原子切换
 * current.properties；目标版本任一文件已存在即拒绝（VERSION_ALREADY_EXISTS / PARTIAL_VERSION_CONFLICT），不覆盖旧密钥；
 * 目录级文件锁串行化并发 rotate；失败回滚本次新建文件且不切换 current；旧版本保留用于历史读取与历史验签。
 */
public final class KeyRingFiles {

    public static final List<String> PROTOCOL_OWNERS = List.of("bank-payment", "bank-channel-mock");
    public static final List<String> ALL_OWNERS = List.of("bank-payment", "bank-channel-mock", "bank-ledger");
    private static final Pattern KEY_ID = Pattern.compile("[A-Za-z0-9._-]{1,48}");
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();

    private KeyRingFiles() {
    }

    public static void init(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new CryptoException("KEY_FILE_ERROR", "创建密钥目录失败");
        }
        try (FileLockHandle ignored = lock(dir)) {
            for (String owner : ALL_OWNERS) {
                Path cur = dir.resolve(owner + ".current.properties");
                if (Files.exists(cur)) {
                    continue;
                }
                publishOwner(dir, owner, "v1", "v1", "v1", "INIT_VERSION_CONFLICT");
            }
        }
    }

    /** 轮换：版本必须先校验不存在，完整发布所有新文件（含对端信任公钥）后最后原子切换 current。 */
    public static void rotate(Path dir, String owner, String signId, String encId, String dataId) {
        if (!ALL_OWNERS.contains(owner)) {
            throw new CryptoException("CONFIG_ERROR", "未知密钥 owner");
        }
        if (!Files.exists(dir.resolve(owner + ".current.properties"))) {
            throw new CryptoException("CONFIG_ERROR", "密钥目录尚未初始化");
        }
        try (FileLockHandle ignored = lock(dir)) {
            publishOwner(dir, owner, signId, encId, dataId, "VERSION_ALREADY_EXISTS");
        }
    }

    private interface FileLockHandle extends AutoCloseable {
        @Override
        void close();
    }

    private static FileLockHandle lock(Path dir) {
        // 同 JVM 内 FileChannel.lock 对重叠区域会抛 OverlappingFileLockException：先按规范化目录路径加进程内可重入锁，
        // 再获取跨进程 OS 文件锁；释放顺序相反，所有路径 try/finally 关闭通道与文件锁，避免句柄泄漏。
        Path canonical = dir.toAbsolutePath().normalize();
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(canonical, k -> new ReentrantLock());
        jvmLock.lock();
        try {
            FileChannel channel = FileChannel.open(dir.resolve(".keyring.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                FileLock lock = channel.lock();
                final boolean[] released = {false};
                return () -> {
                    if (released[0]) {
                        return;
                    }
                    released[0] = true;
                    try {
                        lock.release();
                    } catch (IOException ignored) {
                    }
                    try {
                        channel.close();
                    } catch (IOException ignored) {
                    }
                    jvmLock.unlock();
                };
            } catch (RuntimeException | IOException e) {
                try {
                    channel.close();
                } catch (IOException ignored) {
                }
                throw e;
            }
        } catch (IOException e) {
            jvmLock.unlock();
            throw new CryptoException("KEY_FILE_ERROR", "获取密钥目录锁失败");
        }
    }

    private static void publishOwner(Path dir, String owner, String signId, String encId, String dataId, String conflictCode) {
        for (String id : List.of(signId, encId, dataId)) {
            if (id == null || !KEY_ID.matcher(id).matches()) {
                throw new CryptoException("CONFIG_ERROR", "密钥版本标识非法");
            }
        }
        List<String> targets = new ArrayList<>();
        targets.add(owner + ".sign." + signId + ".priv");
        targets.add(owner + ".sign." + signId + ".pub");
        targets.add(owner + ".enc." + encId + ".priv");
        targets.add(owner + ".enc." + encId + ".pub");
        targets.add(owner + ".data." + dataId + ".key");
        for (String peer : PROTOCOL_OWNERS) {
            if (!owner.equals(peer)) {
                targets.add(peer + ".trust." + owner + ".sign." + signId + ".pub");
                targets.add(peer + ".trust." + owner + ".enc." + encId + ".pub");
            }
        }
        int existing = 0;
        for (String name : targets) {
            if (Files.exists(dir.resolve(name))) {
                existing++;
            }
        }
        if (existing > 0) {
            String code = existing == targets.size() ? conflictCode : "PARTIAL_VERSION_CONFLICT";
            throw new CryptoException(code, "密钥版本已存在或部分发布冲突，禁止覆盖旧密钥（owner=" + owner + "）");
        }
        Sm2.KeyPair sign = Sm2.generate();
        Sm2.KeyPair enc = Sm2.generate();
        byte[] dataKey = Sm3.randomBytes(Sm4Gcm.KEY_BYTES);
        List<Path> created = new ArrayList<>();
        boolean pointersStarted = false;
        try {
            putNew(dir, owner + ".sign." + signId + ".priv", Sm3.hex(sign.privateKey()), created);
            putNew(dir, owner + ".sign." + signId + ".pub", Sm3.hex(sign.publicKey()), created);
            putNew(dir, owner + ".enc." + encId + ".priv", Sm3.hex(enc.privateKey()), created);
            putNew(dir, owner + ".enc." + encId + ".pub", Sm3.hex(enc.publicKey()), created);
            putNew(dir, owner + ".data." + dataId + ".key", Sm3.hex(dataKey), created);
            Path indexFile = dir.resolve(owner + ".index.key");
            if (!Files.exists(indexFile)) {
                putNew(dir, owner + ".index.key", Sm3.hex(Sm3.randomBytes(32)), created);
            }
            for (String peer : PROTOCOL_OWNERS) {
                if (!owner.equals(peer)) {
                    putNew(dir, peer + ".trust." + owner + ".sign." + signId + ".pub", Sm3.hex(sign.publicKey()), created);
                    putNew(dir, peer + ".trust." + owner + ".enc." + encId + ".pub", Sm3.hex(enc.publicKey()), created);
                }
            }
            // 完整发布后，最后一步才原子切换 current 与对端显式 currentEnc 指针（替换允许，因为切换是原子 move）
            String props = "currentSign=" + signId + "\ncurrentEnc=" + encId + "\ncurrentData=" + dataId + "\n";
            String suffix = ".tmp-" + java.util.UUID.randomUUID();
            Path tmp = dir.resolve(owner + ".current" + suffix);
            List<Path> peerTmps = new ArrayList<>();
            List<Path> peerTargets = new ArrayList<>();
            Files.write(tmp, props.getBytes(StandardCharsets.UTF_8));
            for (String peer : PROTOCOL_OWNERS) {
                if (!owner.equals(peer)) {
                    Path ptmp = dir.resolve(peer + ".peer." + owner + ".current" + suffix);
                    Files.write(ptmp, ("currentEnc=" + encId + "\n").getBytes(StandardCharsets.UTF_8));
                    peerTmps.add(ptmp);
                    peerTargets.add(dir.resolve(peer + ".peer." + owner + ".current.properties"));
                }
            }
            try {
                pointersStarted = true;
                for (int i = 0; i < peerTmps.size(); i++) {
                    Files.move(peerTmps.get(i), peerTargets.get(i), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                }
                Files.move(tmp, dir.resolve(owner + ".current.properties"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
                for (Path pt : peerTmps) {
                    Files.deleteIfExists(pt);
                }
            }
        } catch (IOException e) {
            // 回滚本次新建文件；不切换 current，不覆盖任何旧版本
            if (!pointersStarted) {
                for (Path p : created) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                }
            }
            throw new CryptoException("KEY_FILE_ERROR", "发布密钥版本失败，已回滚本次新文件且未切换 current");
        }
    }

    private static void putNew(Path dir, String name, String content, List<Path> created) throws IOException {
        Path target = dir.resolve(name);
        if (Files.exists(target)) {
            throw new IOException("target exists: " + name);
        }
        Path tmp = dir.resolve(".tmp-" + java.util.UUID.randomUUID());
        Files.write(tmp, content.getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        created.add(target);
    }

    private static Properties currentProps(Path dir, String owner) throws IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(dir.resolve(owner + ".current.properties"))) {
            p.load(in);
        }
        return p;
    }

    private static byte[] read(Path file) throws IOException {
        return Sm3.unhex(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    private static List<String> idsOf(Path dir, String prefix, String suffix, String what) throws IOException {
        List<String> ids = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.sorted().toList()) {
                String name = f.getFileName().toString();
                if (name.startsWith(prefix) && name.endsWith(suffix)) {
                    ids.add(name.substring(prefix.length(), name.length() - suffix.length()));
                }
            }
        }
        return ids;
    }

    private static void requireComplete(Path dir, String owner, String purpose, String keyId) throws IOException {
        if (keyId == null || !KEY_ID.matcher(keyId).matches()) {
            throw new CryptoException("CONFIG_ERROR", "current " + purpose + " 配置非法");
        }
        Path priv = dir.resolve(owner + "." + purpose + "." + keyId + ".priv");
        Path pub = dir.resolve(owner + "." + purpose + "." + keyId + ".pub");
        if (!Files.exists(priv) || !Files.exists(pub)) {
            throw new CryptoException("KEY_FILE_INCOMPLETE", "密钥版本不完整（缺少 priv/pub）: " + owner + "." + purpose + "." + keyId);
        }
    }

    public static ProtocolKeyRing loadProtocol(Path dir, String owner) {
        try {
            Properties props = currentProps(dir, owner);
            String curSign = props.getProperty("currentSign");
            String curEnc = props.getProperty("currentEnc");
            requireComplete(dir, owner, "sign", curSign);
            requireComplete(dir, owner, "enc", curEnc);
            ProtocolKeyRing ring = new ProtocolKeyRing(owner);
            for (String keyId : idsOf(dir, owner + ".sign.", ".priv", "sign")) {
                Path pub = dir.resolve(owner + ".sign." + keyId + ".pub");
                if (!Files.exists(pub)) {
                    throw new CryptoException("KEY_FILE_INCOMPLETE", "签名密钥缺少公钥文件");
                }
                byte[] priv = read(dir.resolve(owner + ".sign." + keyId + ".priv"));
                byte[] pubB = read(pub);
                ring.addOwnSigningFrom(keyId, priv, pubB, keyId.equals(curSign));
            }
            for (String keyId : idsOf(dir, owner + ".enc.", ".priv", "enc")) {
                Path pub = dir.resolve(owner + ".enc." + keyId + ".pub");
                if (!Files.exists(pub)) {
                    throw new CryptoException("KEY_FILE_INCOMPLETE", "加密密钥缺少公钥文件");
                }
                byte[] priv = read(dir.resolve(owner + ".enc." + keyId + ".priv"));
                byte[] pubB = read(pub);
                ring.addOwnEncryptionFrom(keyId, priv, pubB, keyId.equals(curEnc));
            }
            String trustPrefix = owner + ".trust.";
            try (Stream<Path> files = Files.list(dir)) {
                for (Path f : files.sorted().toList()) {
                    String name = f.getFileName().toString();
                    if (!name.startsWith(trustPrefix) || !name.endsWith(".pub")) {
                        continue;
                    }
                    String[] seg = name.substring(trustPrefix.length(), name.length() - ".pub".length()).split("\\.");
                    if (seg.length != 3 || !(seg[1].equals("sign") || seg[1].equals("enc"))) {
                        throw new CryptoException("CONFIG_ERROR", "可信公钥文件名非法");
                    }
                    byte[] pub = read(f);
                    if (pub.length != 65) {
                        throw new CryptoException("KEY_FILE_INCOMPLETE", "可信公钥长度非法");
                    }
                    if (seg[1].equals("sign")) {
                        ring.trustSigning(seg[0], seg[2], pub);
                    } else {
                        ring.trustEncryption(seg[0], seg[2], pub);
                    }
                }
            }
            if (ring.currentSignKeyId() == null || ring.currentEncKeyId() == null) {
                throw new CryptoException("KEY_FILE_INCOMPLETE", "缺少当前密钥");
            }
            // 可信对端当前加密版本显式配置（peer 指针文件），**不**按 keyId 字典序推断（v10 必须优先于 v2）
            for (String peer : PROTOCOL_OWNERS) {
                if (!peer.equals(owner)) {
                    Path pf = dir.resolve(owner + ".peer." + peer + ".current.properties");
                    if (!Files.exists(pf)) {
                        throw new CryptoException("CONFIG_ERROR", "缺少对端当前加密版本配置: " + peer);
                    }
                    Properties pp = new Properties();
                    try (var in = Files.newInputStream(pf)) {
                        pp.load(in);
                    }
                    String peerEnc = pp.getProperty("currentEnc");
                    ring.setTrustedEncryptionCurrent(peer, peerEnc);
                }
            }
            return ring;
        } catch (IOException e) {
            throw new CryptoException("KEY_FILE_ERROR", "读取协议密钥失败");
        }
    }

    public static DataKeyRing loadData(Path dir, String owner) {
        try {
            Properties props = currentProps(dir, owner);
            String curData = props.getProperty("currentData");
            if (curData == null || !KEY_ID.matcher(curData).matches()) {
                throw new CryptoException("CONFIG_ERROR", "缺少 currentData");
            }
            Path indexFile = dir.resolve(owner + ".index.key");
            if (!Files.exists(indexFile)) {
                throw new CryptoException("KEY_FILE_INCOMPLETE", "缺少索引密钥");
            }
            byte[] indexKey = read(indexFile);
            if (indexKey.length != 32) {
                throw new CryptoException("CONFIG_ERROR", "索引密钥长度非法");
            }
            Map<String, byte[]> keys = new LinkedHashMap<>();
            for (String keyId : idsOf(dir, owner + ".data.", ".key", "data")) {
                keys.put(keyId, read(dir.resolve(owner + ".data." + keyId + ".key")));
            }
            if (!keys.containsKey(curData)) {
                throw new CryptoException("KEY_FILE_INCOMPLETE", "当前数据密钥版本缺失");
            }
            return new DataKeyRing(indexKey, keys, curData);
        } catch (IOException e) {
            throw new CryptoException("KEY_FILE_ERROR", "读取数据密钥失败");
        }
    }
}
