package app.sharedaytracker;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Small JSON files in the app's own folder. */
class Files {
  private final File root;

  Files(File root) {
    this.root = root;
  }

  private File at(String name) {
    if (name == null || !name.matches("([a-z]{1,12}/)?[A-Za-z0-9-]{1,64}")) return null;
    return new File(root, "store/" + name + ".json");
  }

  synchronized String read(String name) {
    File f = at(name);
    if (f == null || !f.isFile()) return null;
    try {
      return new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
    } catch (IOException e) {
      return null;
    }
  }

  /** Writes to a second file first, so a crash cannot leave half a file. */
  synchronized boolean write(String name, String text) {
    File f = at(name);
    if (f == null || text == null) return false;
    f.getParentFile().mkdirs();
    File part = new File(f.getPath() + ".tmp");
    try (FileOutputStream out = new FileOutputStream(part)) {
      out.write(text.getBytes("UTF-8"));
      out.getFD().sync();
    } catch (IOException e) {
      return false;
    }
    return part.renameTo(f);
  }

  synchronized boolean remove(String name) {
    File f = at(name);
    return f != null && (!f.exists() || f.delete());
  }

  List<String> list(String folder) {
    List<String> out = new ArrayList<String>();
    if (folder == null || !folder.matches("[a-z]{1,12}")) return out;
    String[] names = new File(root, "store/" + folder).list();
    if (names != null) for (String n : names) if (n.endsWith(".json")) out.add(n.substring(0, n.length() - 5));
    return out;
  }
}
