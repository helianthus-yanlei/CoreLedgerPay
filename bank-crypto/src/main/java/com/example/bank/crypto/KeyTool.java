package com.example.bank.crypto;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 运维/测试辅助工具：初始化与轮换受保护外部密钥目录（不打印任何私钥/密钥材料）。
 * 用法：KeyTool init &lt;keyDir&gt; | KeyTool rotate &lt;keyDir&gt; &lt;owner&gt; &lt;newSignId&gt; &lt;newEncId&gt; &lt;newDataId&gt;
 */
public final class KeyTool {

    private KeyTool() {
    }

    public static void main(String[] args) {
        if (args.length == 2 && "init".equals(args[0])) {
            KeyRingFiles.init(Paths.get(args[1]));
            System.out.println("key-dir initialized (keys written only to the external runtime directory)");
            return;
        }
        if (args.length == 6 && "rotate".equals(args[0])) {
            KeyRingFiles.rotate(Paths.get(args[1]), args[2], args[3], args[4], args[5]);
            System.out.println("key-dir rotated for owner " + args[2] + " (old key files retained for historical reads)");
            return;
        }
        System.out.println("usage: KeyTool init <keyDir> | KeyTool rotate <keyDir> <owner> <newSignId> <newEncId> <newDataId>");
        System.exit(2);
    }
}
