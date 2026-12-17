package de.marwinius.packmanager.merge;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackMergerTest {

    private static final String MODERN = "{'pack':{'description':'x','min_format':97,'max_format':130}}";

    private static SourcePack pack(String name, String meta, String... files) {
        TreeMap<String, byte[]> map = new TreeMap<>();
        map.put("pack.mcmeta", bytes(meta));
        for (int i = 0; i < files.length; i += 2) map.put(files[i], bytes(files[i + 1]));
        return SourcePack.of(name, name, map, Set.of());
    }

    private static byte[] bytes(String s) {
        return s.replace('\'', '"').getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, String> unzip(PackMerger.Result r) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(r.zip()))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static PackMerger.Result merge(SourcePack... highFirst) throws Exception {
        return PackMerger.merge(List.of(highFirst), new JsonPrimitive("merged"), null);
    }

    private static String both(String path, String high, String low) throws Exception {
        PackMerger.Result r = merge(pack("high", MODERN, path, high), pack("low", MODERN, path, low));
        assertTrue(r.conflicts().isEmpty(), "should be combined: " + r.conflicts());
        return unzip(r).get(path).replace('"', '\'');
    }

    @Test
    void sameInputGivesSameHash() throws Exception {
        SourcePack a = pack("a", MODERN, "assets/a/x.txt", "1");
        SourcePack b = pack("b", MODERN, "assets/b/x.txt", "2");
        String first = merge(a, b).sha1();
        Thread.sleep(2100); // zip timestamps have 2 s steps
        assertEquals(first, merge(a, b).sha1());
        assertFalse(first.equals(merge(a).sha1()));
    }

    @Test
    void higherPackWinsAndIsReported() throws Exception {
        String path = "assets/minecraft/textures/x.png";
        PackMerger.Result r = merge(pack("high", MODERN, path, "H"), pack("low", MODERN, path, "L"));
        assertEquals("H", unzip(r).get(path));
        assertEquals(List.of(new PackMerger.Conflict(path, "high", "low")), r.conflicts());
        assertTrue(merge(pack("high", MODERN, path, "S"), pack("low", MODERN, path, "S")).conflicts().isEmpty());
    }

    @Test
    void fontsKeepAllProvidersHighFirst() throws Exception {
        assertEquals("{'providers':[{'a':1},{'b':2},{'c':3}]}", both("assets/minecraft/font/default.json",
                "{'providers':[{'a':1},{'b':2}]}", "{'providers':[{'b':2},{'c':3}]}"));
    }

    @Test
    void languagesAtlasesAndSoundsAreCombined() throws Exception {
        assertEquals("{'a':'high','b':'low','c':'high'}", both("assets/minecraft/lang/en_us.json",
                "{'a':'high','c':'high'}", "{'a':'low','b':'low'}"));
        assertEquals("{'sources':[2,1]}", both("assets/minecraft/atlases/blocks.json", "{'sources':[1]}", "{'sources':[2]}"));
        assertEquals("{'x':{'sounds':['l','h']},'y':{'sounds':['l']}}", both("assets/minecraft/sounds.json",
                "{'x':{'sounds':['h']}}", "{'x':{'sounds':['l']},'y':{'sounds':['l']}}"));
        assertEquals("{'x':{'replace':true,'sounds':['h']}}", both("assets/minecraft/sounds.json",
                "{'x':{'replace':true,'sounds':['h']}}", "{'x':{'sounds':['l']}}"));
    }

    @Test
    void customModelDataOfTheSameItemIsCombined() throws Exception {
        assertEquals("{'parent':'p','overrides':[{'predicate':{'custom_model_data':1},'model':'h1'},"
                        + "{'predicate':{'custom_model_data':2},'model':'l2'},{'predicate':{'custom_model_data':5},'model':'h5'}]}",
                both("assets/minecraft/models/item/paper.json",
                        "{'parent':'p','overrides':[{'predicate':{'custom_model_data':5},'model':'h5'},{'predicate':{'custom_model_data':1},'model':'h1'}]}",
                        "{'parent':'p','overrides':[{'predicate':{'custom_model_data':1},'model':'l1'},{'predicate':{'custom_model_data':2},'model':'l2'}]}"));
        assertEquals("{'model':{'type':'range_dispatch','property':'custom_model_data','entries':[{'threshold':1,'model':'h'},"
                        + "{'threshold':2,'model':'l'}],'fallback':'f'}}",
                both("assets/minecraft/items/paper.json",
                        "{'model':{'type':'range_dispatch','property':'custom_model_data','entries':[{'threshold':1,'model':'h'}]}}",
                        "{'model':{'type':'minecraft:range_dispatch','property':'minecraft:custom_model_data','index':0,"
                                + "'entries':[{'threshold':1,'model':'x'},{'threshold':2,'model':'l'}],'fallback':'f'}}"));
        assertEquals("{'model':{'type':'select','property':'custom_model_data','cases':[{'when':['a','b'],'model':'h'},"
                        + "{'when':['c'],'model':'l'}]}}",
                both("assets/minecraft/items/stick.json",
                        "{'model':{'type':'select','property':'custom_model_data','cases':[{'when':['a','b'],'model':'h'}]}}",
                        "{'model':{'type':'select','property':'custom_model_data','cases':[{'when':['b','c'],'model':'l'}]}}"));
    }

    @Test
    void metaCoversAllVersionsAndOverlaysDontCollide() throws Exception {
        String old = "{'pack':{'description':'x','pack_format':34,'supported_formats':{'min_inclusive':34,'max_inclusive':46}},"
                + "'overlays':{'entries':[{'directory':'new','formats':[40,46]}]}}";
        String modern = "{'pack':{'description':'x','min_format':[75,1],'max_format':130},"
                + "'overlays':{'entries':[{'directory':'new','min_format':97,'max_format':130}]}}";
        PackMerger.Result r = merge(pack("A b", old, "new/assets/a/x", "1", "unused/assets/a/x", "0"), pack("c", modern, "new/assets/a/x", "2"));
        Map<String, String> files = unzip(r);
        assertEquals(Set.of("pack.mcmeta", "o0_ab_new/assets/a/x", "o1_c_new/assets/a/x"), files.keySet());
        JsonObject pack = JsonMerge.parse(files.get("pack.mcmeta").getBytes()).getAsJsonObject("pack");
        assertEquals("[34,130]", pack.get("supported_formats").toString());
        assertEquals(34, pack.get("min_format").getAsInt());

        // Versions after 1.21.8 refuse packs that still have the old field.
        assertFalse(unzip(merge(pack("m", MODERN, "assets/a/x", "1"))).get("pack.mcmeta").contains("supported_formats"));
    }
}
