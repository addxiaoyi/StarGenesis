package dev.stargenesis.paper.integration;

import dev.stargenesis.integrations.*;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RecipeCatalogControllerTest {
    private final List<String> messages=new ArrayList<>();
    private boolean allowed=true;
    private Runnable afterReply=()->{};
    private final CommandSender sender=(CommandSender)Proxy.newProxyInstance(CommandSender.class.getClassLoader(),new Class<?>[]{CommandSender.class},
            (p,m,a)->switch(m.getName()) {
                case "hasPermission" -> { assertEquals("stargenesis.recipes",a[0]); yield allowed; }
                case "sendMessage" -> { messages.add((String)a[0]); afterReply.run(); yield null; }
                default -> throw new AssertionError(m.getName());
            });
    @Test void permissionUsageAndInvalidKeysNeverTouchTheProvider() {
        var calls=new AtomicInteger(); var controller=new RecipeCatalogController(()-> { calls.incrementAndGet();return null; });
        allowed=false; controller.handle(sender,new String[]{"status"}); allowed=true;
        for(var args:List.of(new String[]{"inspect"},new String[]{"list","POT","TEAPOT"},new String[]{"inspect","TEAPOT","TEAPOT","missing_namespace"},
                new String[]{"list","POT","FLEX","0"},new String[]{"list","UNKNOWN","FLEX"},new String[]{"list","POT","FLEX","129"})) controller.handle(sender,args);
        assertEquals(0,calls.get()); assertTrue(messages.getFirst().contains("permission denied"));
    }
    @Test void providerIsDiscoveredAgainAndMissingOrLinkageFailureIsReported() {
        var calls=new AtomicInteger(); var controller=new RecipeCatalogController(()-> { if(calls.incrementAndGet()==1) return null;throw new NoSuchMethodError("old API"); });
        controller.handle(sender,new String[]{"status"});controller.handle(sender,new String[]{"status"});
        assertEquals(2,calls.get());assertTrue(messages.getFirst().contains("已停用"));assertTrue(messages.getLast().contains("NoSuchMethodError"));
    }
    @Test void pagesAndMetadataOutputAreBoundedAndMissingDefinitionsStayMissing() {
        var calls=new AtomicInteger();
        RecipeCatalog catalog=new RecipeCatalog() {
            public String integrationId(){return "senluo.cookery";}
            public Summary summary(){throw new AssertionError();}
            public List<String> list(Appliance a,Family f){return java.util.stream.IntStream.range(0,2048).mapToObj(i->"test:r"+i).toList();}
            public Optional<Definition> inspect(Key key){ calls.incrementAndGet();return key.id().equals("test:missing")?Optional.empty():Optional.of(new Definition(key,Map.of("lore",List.of("a".repeat(1024))))); }
            public AdapterVerification verify(InstalledPlugin p){throw new AssertionError();}
        };
        var controller=new RecipeCatalogController(()->catalog);
        controller.handle(sender,new String[]{"list","pot","flex","2"});assertEquals(17,messages.size());
        assertEquals("test:r16",messages.get(1));assertEquals("test:r31",messages.getLast()); messages.clear();
        controller.handle(sender,new String[]{"inspect","pot","flex","test:missing"});assertTrue(messages.getLast().contains("尚未加载"));
        controller.handle(sender,new String[]{"inspect","pot","flex","test:present"});assertEquals(2,calls.get());
        assertTrue(messages.getLast().length()<260);
    }

    @Test void permissionRevokedDuringLookupPreventsRecipeRead() {
        var reads=new AtomicInteger(); RecipeCatalog service=service(reads);
        new RecipeCatalogController(()->{allowed=false;return service;}).handle(sender,new String[]{"list","pot","flex"});
        assertEquals(0,reads.get());assertTrue(messages.isEmpty());
    }

    @Test void permissionRevokedAfterFirstLineSuppressesRecipePage() {
        afterReply=()->allowed=false;
        new RecipeCatalogController(()->service(new AtomicInteger())).handle(sender,new String[]{"list","pot","flex"});
        assertEquals(1,messages.size());
    }

    @Test void metadataTruncationKeepsWholeCharactersWithinTheExistingUtf16Budget() {
        assertEquals("lore=" + "a".repeat(239) + "…", inspectValue("a".repeat(239) + "🚀tail"));
        assertEquals("lore=" + "a".repeat(238) + "🚀…", inspectValue("a".repeat(238) + "🚀tail"));
        assertEquals("lore=" + "🚀".repeat(120) + "…", inspectValue("🚀".repeat(121)));
    }

    @Test void metadataExactlyAtTheUtf16BudgetKeepsItsValidFinalPair() {
        assertEquals("lore=" + "a".repeat(238) + "🚀", inspectValue("a".repeat(238) + "🚀"));
        assertEquals("lore=" + "a".repeat(240), inspectValue("a".repeat(240)));
        assertEquals("lore=", inspectValue(""));
    }

    @Test void malformedMetadataAndControlCharactersDoNotReachTheSender() {
        assertEquals("lore=before\uFFFDmid\uFFFD🚀    end", inspectValue("before\uD800mid\uDC00🚀\n\u202e\u2029§end"));
    }

    private String inspectValue(String value) {
        messages.clear();
        RecipeCatalog catalog = new RecipeCatalog() {
            public String integrationId() { throw new AssertionError(); }
            public Summary summary() { throw new AssertionError(); }
            public List<String> list(Appliance a, Family f) { throw new AssertionError(); }
            public Optional<Definition> inspect(Key key) { return Optional.of(new Definition(key, Map.of("lore", value))); }
            public AdapterVerification verify(InstalledPlugin plugin) { throw new AssertionError(); }
        };
        assertTrue(new RecipeCatalogController(() -> catalog).handle(sender, new String[]{"inspect", "pot", "flex", "test:item"}));
        assertEquals(2, messages.size());
        assertTrue(messages.getLast().length() <= 246);
        return messages.getLast();
    }

    private RecipeCatalog service(AtomicInteger reads) {
        return new RecipeCatalog() {
            public String integrationId(){return "senluo.cookery";}
            public Summary summary(){throw new AssertionError();}
            public List<String> list(Appliance a,Family f){reads.incrementAndGet();return List.of("test:one","test:two");}
            public Optional<Definition> inspect(Key key){throw new AssertionError();}
            public AdapterVerification verify(InstalledPlugin plugin){throw new AssertionError();}
        };
    }
}
