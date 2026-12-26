package app.sharedaytracker;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** One encrypted text file. */
class Secret {
  private static final byte SEALED = 1;
  private final File file;
  private final Safe safe;

  Secret(File file, Safe safe) {
    this.file = file;
    this.safe = safe;
  }

  synchronized boolean exists() {
    return file.length() > 0;
  }

  /** Returns null when there is nothing, or when it cannot be unlocked. */
  synchronized String read() {
    if (!exists()) return null;
    try {
      byte[] b = java.nio.file.Files.readAllBytes(file.toPath());
      if (b[0] == SEALED) return new String(safe.open(Arrays.copyOfRange(b, 1, b.length)), StandardCharsets.UTF_8);
      String old = new String(b, StandardCharsets.UTF_8); // saved by version 1.4 or earlier: encrypt it now
      write(old);
      return old;
    } catch (IOException | GeneralSecurityException | RuntimeException e) {
      return null;
    }
  }

  synchronized boolean write(String text) {
    File part = new File(file.getPath() + ".tmp");
    try {
      byte[] b = safe.seal(text.getBytes(StandardCharsets.UTF_8)), out = new byte[b.length + 1];
      out[0] = SEALED;
      System.arraycopy(b, 0, out, 1, b.length);
      try (FileOutputStream f = new FileOutputStream(part)) {
        f.write(out);
        f.getFD().sync();
      }
      return part.renameTo(file);
    } catch (IOException | GeneralSecurityException | RuntimeException e) {
      return false;
    }
  }

  synchronized boolean clear() {
    return !file.exists() || file.delete();
  }
}
