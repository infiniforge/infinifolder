import android.content.*;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;

/** Run against the actual APK on ART with isolated disposable storage. */
public class DiskCacheRuntimeCheck {
  static final Map<String, Object> values = new HashMap<>();
  static Object prefs, editor;
  static Object call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
    return target.getClass().getMethod(name, types).invoke(target, args);
  }
  static Object allocate(Object cache, String name) throws Exception {
    return call(cache, "allocate", new Class[]{String.class, Long.class}, name, Long.valueOf(700));
  }
  static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
  public static void main(String[] args) {
    try { run(args); } catch(Throwable failure) { failure.printStackTrace(System.out); System.exit(1); }
  }
  static void run(String[] args) throws Exception {
    File root = new File(args[0]); root.mkdirs();
    Class<?> paths=Class.forName("com.infinifolder.storage.FolderDataPaths");
    Object pathsInstance=paths.getField("INSTANCE").get(null);
    Method prepare=paths.getDeclaredMethod("prepare",File.class,File.class);prepare.setAccessible(true);
    File legacy=new File(root,"legacy");
    File archive=new File(root,"infini/folder/cache");
    prepare.invoke(pathsInstance,legacy,archive);
    check(archive.isDirectory(),"create archive cache");
    check(archive.delete(),"remove archive cache");
    check(archive.getParentFile().delete(),"remove folder parent");
    check(archive.getParentFile().getParentFile().delete(),"remove infini parent");
    prepare.invoke(pathsInstance,legacy,archive);
    check(archive.isDirectory(),"recreate archive cache and parents on next access");
    check(archive.delete(),"remove archive cache again");
    try(FileOutputStream blocked=new FileOutputStream(archive)) { blocked.write(1); }
    try { prepare.invoke(pathsInstance,legacy,archive); throw new AssertionError("blocked cache must report failure"); }
    catch(InvocationTargetException expected) { check(expected.getCause() instanceof IOException,"expected archive path error"); }
    check(archive.delete(),"remove blocking test file");
    archive.getParentFile().delete();archive.getParentFile().getParentFile().delete();
    System.out.println("PASS: infini/folder/cache recreation, missing parents, blocked-path failure");
    editor = Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(), new Class[]{SharedPreferences.Editor.class}, (p,m,a) -> {
      if (m.getName().startsWith("put")) { values.put((String)a[0], a[1]); return p; }
      if (m.getName().equals("commit")) return true;
      return null;
    });
    prefs = Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(), new Class[]{SharedPreferences.class}, (p,m,a) -> {
      if (m.getName().equals("edit")) return editor;
      if (m.getName().startsWith("get") && a != null && a.length == 2) return values.getOrDefault(a[0],a[1]);
      return null;
    });
    Context context = new ContextWrapper(null) {
      public Context getApplicationContext() { return this; }
      public File getCacheDir() { return root; }
      public SharedPreferences getSharedPreferences(String name,int mode) { return (SharedPreferences)prefs; }
    };
    Class<?> type=Class.forName("com.infinifolder.storage.DiskCache");
    Constructor<?> constructor=type.getDeclaredConstructor(Context.class);constructor.setAccessible(true);
    Object cache=constructor.newInstance(context);
    call(cache,"configure",new Class[]{long.class,long.class,long.class},1024L,0L,0L);
    File directory=(File)call(cache,"getDirectory",new Class[]{});
    check(directory.delete(),"remove empty root");
    Object first=allocate(cache,"first.bin");
    File firstFile=(File)call(first,"getFile",new Class[]{});
    try(OutputStream out=(OutputStream)call(first,"output",new Class[]{File.class},firstFile)) { out.write(new byte[700]); }
    call(first,"complete",new Class[]{String.class},(Object)null);
    call(first,"close",new Class[]{});
    Object second=allocate(cache,"second.bin");
    check(!firstFile.exists(),"unchanged idle entry must rotate out under pressure");
    try { allocate(cache,"third.bin"); throw new AssertionError("active reservation must stay protected"); }
    catch(InvocationTargetException expected) { check(expected.getCause().getClass().getSimpleName().equals("CacheCapacityException"),"expected capacity rejection"); }
    call(second,"close",new Class[]{});
    check(directory.delete(),"incomplete reservation must be cleaned up");
    Object recovered=allocate(cache,"after-clear.bin");call(recovered,"close",new Class[]{});
    check(directory.delete(),"final cleanup");root.delete();
    System.out.println("PASS: removed cache root recovery, unchanged idle LRU eviction, active lease protection, incomplete cleanup");
    System.exit(0);
  }
}
