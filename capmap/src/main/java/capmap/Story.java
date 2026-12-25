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
}
