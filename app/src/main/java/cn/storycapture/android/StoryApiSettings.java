package cn.storycapture.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import cn.storycapture.android.StoryApi.Endpoint;
import cn.storycapture.android.StoryApi.Protocol;

final class StoryApiSettings {
    private static final String ALIAS = "storycapture.ai.credentials.v1";
    private final SharedPreferences preferences;

    StoryApiSettings(Context context) {
        preferences = context.getSharedPreferences("story-ai", Context.MODE_PRIVATE);
    }

    Protocol activeProtocol() {
        return Protocol.ANTHROPIC.name().equals(preferences.getString("protocol", ""))
                ? Protocol.ANTHROPIC : Protocol.OPENAI;
    }

    Endpoint endpoint(Protocol protocol) {
        return new Endpoint(protocol, preferences.getString(name(protocol, "base"), protocol.defaultBase),
                preferences.getString(name(protocol, "workspace"), ""));
    }

    String model(Protocol protocol) { return preferences.getString(name(protocol, "model"), ""); }

    boolean hasKey(Protocol protocol) {
        return preferences.contains(name(protocol, "secret")) && preferences.contains(name(protocol, "iv"));
    }

    String resolveKey(Endpoint endpoint, String entered) throws IOException {
        if (!entered.trim().isEmpty()) return StoryApi.validateKey(entered);
        Protocol protocol = endpoint.protocol();
        if (!hasKey(protocol) || !endpoint.base().equals(endpoint(protocol).base())) {
            throw new IllegalArgumentException("请为此 API 地址输入或导入密钥。");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(false), new GCMParameterSpec(128,
                    Base64.getDecoder().decode(preferences.getString(name(protocol, "iv"), ""))));
            cipher.updateAAD(associatedData(endpoint));
            return new String(cipher.doFinal(Base64.getDecoder().decode(preferences.getString(name(protocol, "secret"), ""))),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException | IOException failure) {
            throw new IOException("无法读取已保存的密钥，请重新导入。");
        }
    }

    void save(Endpoint endpoint, String model, String entered) throws IOException {
        Protocol protocol = endpoint.protocol();
        String key = resolveKey(endpoint, entered);
        var edit = preferences.edit().putString("protocol", protocol.name())
                .putString(name(protocol, "base"), endpoint.base()).putString(name(protocol, "model"), model)
                .putString(name(protocol, "workspace"), endpoint.workspace());
        if (!entered.trim().isEmpty()) {
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(true));
                cipher.updateAAD(associatedData(endpoint));
                edit.putString(name(protocol, "secret"), Base64.getEncoder().encodeToString(
                        cipher.doFinal(key.getBytes(StandardCharsets.UTF_8))));
                edit.putString(name(protocol, "iv"), Base64.getEncoder().encodeToString(cipher.getIV()));
            } catch (GeneralSecurityException | IOException failure) {
                throw new IOException("无法加密密钥，设置未保存。");
            }
        }
        if (!edit.commit()) throw new IOException("无法保存 API 设置，请检查可用空间。");
    }

    void forgetKey(Protocol protocol) throws IOException {
        if (!preferences.edit().remove(name(protocol, "secret")).remove(name(protocol, "iv")).commit()) {
            throw new IOException("无法清除密钥，请重试。");
        }
    }

    private static String name(Protocol protocol, String field) {
        return protocol == Protocol.OPENAI ? field : "anthropic." + field;
    }

    private static byte[] associatedData(Endpoint endpoint) {
        return name(endpoint.protocol(), endpoint.base()).getBytes(StandardCharsets.UTF_8);
    }

    private static SecretKey encryptionKey(boolean create) throws GeneralSecurityException, IOException {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (keys.getKey(ALIAS, null) instanceof SecretKey key) return key;
        if (!create) throw new GeneralSecurityException("Missing installation key");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}
