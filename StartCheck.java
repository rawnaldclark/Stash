import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** On the phone, with the APK on the class path: every Stash class is loaded (its patterns are compiled then), and every pattern written in the code. */
public class StartCheck {
    public static void main(String[] a) throws Exception {
        System.out.println("ANDROID " + android.os.Build.VERSION.RELEASE + " (" + android.os.Build.VERSION.SDK_INT + ")");
        int n = 0, bad = 0;
        BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(a[1]), StandardCharsets.UTF_8));
        for (String line; (line = r.readLine()) != null; ) {
            String[] p = line.split("\t", 3); // where, flags, pattern (\n and \t written as such by the regex itself)
            n++;
            try { Pattern.compile(p[2], Integer.parseInt(p[1])); }
            catch (Throwable t) { bad++; System.out.println("PATTERN " + p[0] + " " + t.getClass().getSimpleName() + ": " + first(t) + " :: " + cut(p[2])); }
        }
        System.out.println("patterns " + n + ", not read " + bad);
        n = 0; int broken = 0; Map<String, Integer> other = new TreeMap<>();
        ClassLoader loader = StartCheck.class.getClassLoader();
        Set<String> seen = new HashSet<>();
        for (Enumeration<String> e = new dalvik.system.DexFile(a[0]).entries(); e.hasMoreElements(); ) {
            String name = e.nextElement();
            if (!name.startsWith("com.stash.")) continue;
            n++;
            try { Class.forName(name, true, loader); }
            catch (Throwable t) {
                Throwable c = t; while (c.getCause() != null) c = c.getCause();
                boolean ours = c instanceof PatternSyntaxException || c instanceof NoSuchMethodError || c instanceof NoSuchFieldError
                    || c instanceof IllegalArgumentException || c instanceof VerifyError || c instanceof IncompatibleClassChangeError;
                if (ours && seen.add(first(c) + name.split("\\$")[0])) { broken++; System.out.println("CLASS " + name + " " + c.getClass().getSimpleName() + ": " + cut(first(c))); }
                String k = c.getClass().getSimpleName() + " " + cut(first(c)); other.put(k, other.containsKey(k) ? other.get(k) + 1 : 1);
            }
        }
        System.out.println("classes " + n + ", broken " + broken);
        int shown = 0; for (Map.Entry<String, Integer> o : other.entrySet()) if (shown++ < 25) System.out.println("  " + o.getValue() + "x " + o.getKey());
        System.out.flush(); Runtime.getRuntime().halt(0);
    }
    static String first(Throwable t) { String m = String.valueOf(t.getMessage()); int i = m.indexOf('\n'); return i < 0 ? m : m.substring(0, i); }
    static String cut(String s) { return s.length() > 150 ? s.substring(0, 150) + "..." : s; }
}
