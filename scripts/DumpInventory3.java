import org.develnext.jphp.json.JsonExtension;
import org.develnext.jphp.zend.ext.ZendExtension;
import php.runtime.env.CompileScope;
import php.runtime.env.Environment;
import php.runtime.ext.SPLExtension;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.util.*;

public class DumpInventory3 {
    public static void main(String[] a) throws Exception {
        CompileScope s = new CompileScope();
        s.registerExtension(new ZendExtension());
        s.registerExtension(new JsonExtension());
        s.registerExtension(new SPLExtension());
        for (String c : new String[]{
                "org.develnext.jphp.ext.xml.XmlExtension",
                "org.develnext.jphp.ext.crypto.CryptoExtension",
                "org.develnext.jphp.parser.ParserExtension"}) {
            try { s.registerExtension(c); System.err.println("registered " + c); }
            catch (Throwable t) { System.err.println("skip " + c + ": " + t); }
        }
        new Environment(s, new ByteArrayOutputStream());
        List<String> fn = new ArrayList<>(s.getFunctionMap().keySet());
        List<String> cl = new ArrayList<>(s.getClassMap().keySet());
        Collections.sort(fn); Collections.sort(cl);
        PrintWriter pf = new PrintWriter(a[0] + ".functions.txt");
        for (String k : fn) pf.println(k.toLowerCase());
        pf.close();
        PrintWriter pc = new PrintWriter(a[0] + ".classes.txt");
        for (String k : cl) pc.println(k.toLowerCase());
        pc.close();
        System.err.println("functions=" + fn.size() + " classes=" + cl.size());
    }
}
