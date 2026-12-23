// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.config.TreasuryProperties;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** Keeps beneficiary account numbers inside this service: others see a key, people see the last four digits. */
@Component
public class Masking {
    private static final String HMAC = "HmacSHA256";
    private final SecretKeySpec secret;

    public Masking(TreasuryProperties properties) {
        this.secret = new SecretKeySpec(properties.intake().accountSecret().getBytes(StandardCharsets.UTF_8), HMAC);
    }

    /** The same account of the same tenant always gets the same key. */
    public String key(String tenant, String account) {
        return hmac(secret, tenant + ":" + account).substring(0, 24);
    }

    public static String lastFour(String account) {
        return "•••• " + account.substring(Math.max(0, account.length() - 4));
    }

    public static String hmac(SecretKeySpec secret, String text) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(secret);
            return HexFormat.of().formatHex(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }
}
