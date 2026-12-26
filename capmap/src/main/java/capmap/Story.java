package capmap;

import java.nio.file.*;
import java.util.*;

/** A story whose acceptance criteria were already split by another tool: {"title": "...", "criteria": [{"id": "AC1", "text": "..."}]}. */
final class Story {
    record Criterion(String id, String text) {
        /** Changes when the wording changes, so an old verdict cannot be reused for a new requirement. */
        String key() { return Extractor.sha(text).substring(0, 8); }
    }
    final String slug, title; final List<Criterion> criteria = new ArrayList<>();

    static Story read(Path file) throws Exception {
        Object o;
        try { o = Json.read(Files.readString(file)); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException(file + " is not valid JSON: " + e.getMessage()); }
        catch (java.nio.charset.CharacterCodingException e) { throw new IllegalArgumentException(file + " is not UTF-8 text"); }
        return new Story(slug(file.getFileName().toString().replaceFirst("\\.[^.]+$", "")), o);
    }
    static String slug(String s) { String r = s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "-").replaceAll("^-|-$", ""); return r.isEmpty() ? "story" : r; }

    Story(String slug, Object json) {
        this.slug = slug;
        if (!(json instanceof Map<?, ?> m) || !(m.get("criteria") instanceof List<?> l) || l.isEmpty())
            throw new IllegalArgumentException("A story must look like {\"title\": \"...\", \"criteria\": [{\"id\": \"AC1\", \"text\": \"...\"}]}");
        title = m.get("title") instanceof String t && !t.isBlank() ? t.trim() : slug;
        Set<String> ids = new HashSet<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> c) || !(c.get("id") instanceof String id) || !id.matches("[\\w.-]+") || !(c.get("text") instanceof String text) || text.isBlank())
                throw new IllegalArgumentException("Criterion " + (criteria.size() + 1) + " needs an id without spaces, such as \"AC1\", and a text");
            if (!ids.add(id)) throw new IllegalArgumentException("Two acceptance criteria are called " + id);
            criteria.add(new Criterion(id, text.replaceAll("\\s+", " ").trim()));
        }
    }

    /** json = the story in the one structure there is, or null if problems have to be solved first. */
    record Checked(String json, int criteria, List<String> changed, List<String> problems, List<String> remarks) {}

    /** Checks what a BRD skill wrote, whichever one it was. What can be put right without guessing is put right and reported. */
    static Checked check(Path file) throws Exception {
        List<String> changed = new ArrayList<>(), problems = new ArrayList<>(), remarks = new ArrayList<>(); Object o;
        try { String s = Files.readString(file); if (s.startsWith("\uFEFF")) s = s.substring(1); o = Json.read(s); }
        catch (IllegalArgumentException e) { return new Checked(null, 0, changed, List.of("not valid JSON: " + e.getMessage()), remarks); }
        catch (java.nio.charset.CharacterCodingException e) { return new Checked(null, 0, changed, List.of("not UTF-8 text"), remarks); }
        if (!(o instanceof Map<?, ?> m) || !(m.get("criteria") instanceof List<?> l)) return new Checked(null, 0, changed, List.of("no list called \"criteria\" at the top level"), remarks);
        if (l.isEmpty()) problems.add("the list \"criteria\" is empty");
        String title = m.get("title") instanceof String t && !t.isBlank() ? tidy(t) : null;
        if (title == null) { title = slug(file.getFileName().toString().replaceFirst("\\.[^.]+$", "")); changed.add("title was missing, now \"" + title + "\""); }
        for (Object k : m.keySet()) if (!Set.of("title", "criteria").contains(k)) changed.add("left out the field \"" + k + "\"");

        List<String> ids = new ArrayList<>();
        for (Object c : l) { Object id = c instanceof Map<?, ?> x ? x.get("id") : null; ids.add(id instanceof String || id instanceof Number ? String.valueOf(id).trim() : ""); }
        Set<String> used = new HashSet<>(); Map<String, String> texts = new HashMap<>(); List<Object> all = new ArrayList<>();
        for (int n = 0; n < l.size(); n++) {
            String was = ids.get(n), id = was.replaceAll("[^\\w.-]+", "-").replaceAll("^-+|-+$", ""); int next = n + 1;
            if (id.isEmpty()) { do id = "AC" + next++; while (ids.contains(id) || used.contains(id)); changed.add("criterion " + (n + 1) + " had no usable id, now " + id); }
            else if (!id.equals(was)) changed.add("id \"" + was + "\" is now " + id);
            if (!used.add(id)) problems.add("two criteria are called " + id);
            Object c = l.get(n), text = c instanceof Map<?, ?> x ? x.get("text") : c;
            if (!(text instanceof String s) || s.isBlank()) { problems.add(id + " has no \"text\""); continue; }
            if (c instanceof Map<?, ?> x) for (Object k : x.keySet()) if (!Set.of("id", "text").contains(k)) changed.add(id + ": left out the field \"" + k + "\"");
            String clean = tidy(s), same = texts.putIfAbsent(clean.toLowerCase(Locale.ROOT), id);
            if (same != null) remarks.add(id + " says the same as " + same);
            if (clean.matches("(?s).*(\\b(TBD|TODO|TBC)\\b|\\?\\?).*")) remarks.add(id + " has an open point: " + clean);
            Map<String, Object> one = new LinkedHashMap<>(); one.put("id", id); one.put("text", clean); all.add(one);
        }
        Map<String, Object> story = new LinkedHashMap<>(); story.put("title", title); story.put("criteria", all);
        return new Checked(problems.isEmpty() ? Json.write(story) : null, all.size(), changed, problems, remarks);
    }
    private static String tidy(String s) { return s.replaceAll("\\s+", " ").trim(); }
}
