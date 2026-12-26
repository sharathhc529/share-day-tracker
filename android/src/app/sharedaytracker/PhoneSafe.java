package app.sharedaytracker;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Encrypts with a key held by Android's Keystore, so it cannot be copied off the phone. */
class PhoneSafe implements Safe {
  private static final String NAME = "share-day-tracker";

  private static synchronized SecretKey key() throws GeneralSecurityException {
    try {
      KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
      ks.load(null);
      SecretKey k = (SecretKey) ks.getKey(NAME, null);
      if (k != null) return k;
    } catch (IOException e) {
      throw new GeneralSecurityException(e);
    }
    KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
    g.init(new KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .build());
    return g.generateKey();
  }

  @Override
  public byte[] seal(byte[] plain) throws GeneralSecurityException {
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.ENCRYPT_MODE, key());
    byte[] iv = c.getIV(), body = c.doFinal(plain), out = Arrays.copyOf(iv, iv.length + body.length);
    System.arraycopy(body, 0, out, iv.length, body.length);
    return out;
  }

  @Override
  public byte[] open(byte[] b) throws GeneralSecurityException {
    if (b.length < 28) throw new GeneralSecurityException("too short");
    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
    c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, b, 0, 12));
    return c.doFinal(b, 12, b.length - 12);
  }
}
