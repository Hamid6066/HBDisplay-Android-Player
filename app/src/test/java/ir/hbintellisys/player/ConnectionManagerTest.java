package ir.hbintellisys.player;
import java.util.ArrayList;
public final class ConnectionManagerTest {
    @org.junit.Test public void testMigrationRoutes() { main(new String[0]); }
    static void expect(boolean b, String msg) { if (!b) throw new AssertionError(msg); }
    public static void main(String[] args) {
        ConnectionManager m = new ConnectionManager("aftab");
        ArrayList<String> calls = new ArrayList<>();
        ConnectionManager.Probe offlinePrimary = o -> {
            calls.add(o);
            return o.equals(m.primary()) ? ConnectionManager.Result.UNAVAILABLE : ConnectionManager.Result.OK;
        };
        m.tick(offlinePrimary,0);
        m.tick(offlinePrimary,15000);
        expect(m.active()==null && calls.size()==2,"No early fallback");
        m.tick(offlinePrimary,30000);
        expect(m.fallback().equals(m.active()),"Fallback after three failures");
        ConnectionManager.Probe ok = o -> ConnectionManager.Result.OK;
        m.tick(ok,90000);m.tick(ok,150000);
        expect(m.fallback().equals(m.active()),"No early failback");
        m.tick(ok,210000);
        expect(m.primary().equals(m.active()),"Three recovery probes");
        calls.clear();
        m.tick(o->{calls.add(o);return ConnectionManager.Result.REJECTED;},225000);
        expect(m.isRejected() && m.active()==null && calls.size()==1,"Rejection stops route switching");
        m.tick(o->{calls.add(o);return ConnectionManager.Result.UNAVAILABLE;},240000);
        expect(m.isRejected() && calls.size()==2 && calls.get(1).equals(m.primary()),"No bypass after refusal");
        m.tick(ok,255000);expect(!m.isRejected() && m.primary().equals(m.active()),"Reauth recovery");
        expect(m.requestUrl(m.primary()+"/media/a.jpg?_=",m.fallback()).equals(m.fallback()+"/media/a.jpg?_="),"Mapping");
        for (String bad : new String[]{"http://aftab.display.hbintellisys.ir/","https://setareh.display.hbintellisys.ir/","https://aftab.display.hbintellisys.ir.evil.org/","https://aftab.display.hbintellisys.ir:444/","https://user@aftab.display.hbintellisys.ir/"})
            expect(!m.isAllowedOrigin(bad),"Origin rejection: "+bad);
        ConnectionManager n=new ConnectionManager("setareh");
        n.tick(o->ConnectionManager.Result.OK,0);
        expect(n.primary().equals(n.active()),"Primary startup");
        n.tick(o->ConnectionManager.Result.UNAVAILABLE,15000);
        expect(n.active()==null,"Offline");
        n.tick(o->ConnectionManager.Result.OK,30000);
        expect(n.primary().equals(n.active()),"Primary restored");
        ConnectionManager f=new ConnectionManager("setareh");
        f.tick(o->ConnectionManager.Result.UNAVAILABLE,0);
        f.tick(o->ConnectionManager.Result.UNAVAILABLE,15000);
        f.tick(o->o.equals(f.fallback())?ConnectionManager.Result.REJECTED:ConnectionManager.Result.UNAVAILABLE,30000);
        expect(f.isRejected() && f.active()==null,"Fallback denial blocks");
        calls.clear();
        f.tick(o->{calls.add(o);return ConnectionManager.Result.UNAVAILABLE;},45000);
        expect(f.isRejected() && calls.size()==1 && calls.get(0).equals(f.fallback()),"No primary bypass after fallback denial");
        f.tick(ok,60000);
        expect(f.fallback().equals(f.active()),"Fallback reauth");
        System.out.println("PASS: failover, failback, rejection, origin isolation, outage, recovery");
    }
}
