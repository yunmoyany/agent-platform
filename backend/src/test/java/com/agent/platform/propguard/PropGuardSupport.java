package com.agent.platform.propguard;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared static-parsing helpers for the Spring configuration binding consistency guard.
 *
 * <p>Scans {@code @Value} placeholders and {@code @ConfigurationProperties} classes in Java source,
 * flattens {@code application.yml}, and parses {@code .env.example} / {@code docker-compose.yml}
 * environment blocks. Pure file parsing + reflection only; no Spring context, no DB / Redis /
 * network connection.</p>
 */
final class PropGuardSupport {

    private PropGuardSupport() {
    }

    static final Path APP_YML = Path.of("backend", "src", "main", "resources", "application.yml");
    static final Path ENV_EXAMPLE = Path.of(".env.example");
    static final Path COMPOSE = Path.of("docker-compose.yml");
    static final Path MAIN_JAVA = Path.of("backend", "src", "main", "java");

    /** Framework / third-party property prefixes skipped in the yml consumability cross-check. */
    static final Set<String> SKIP_YML_PREFIXES = Set.of(
            "spring.", "management.", "mybatis-plus.", "logging.", "server.", "spring.ai.");

    private static final Pattern VALUE_ANNOTATION = Pattern.compile("@Value\\(\"");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{");
    private static final Pattern CONFIG_PROPS = Pattern.compile(
            "@ConfigurationProperties\\(\\s*prefix\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern CLASS_NAME = Pattern.compile("(?:class|record)\\s+(\\w+)");
    private static final Pattern PACKAGE = Pattern.compile("package\\s+([\\w.]+);");
    private static final Pattern SAME_LINE_TYPE = Pattern.compile(
            "@Value\\(\"\\$\\{[^}]*\\}\"\\)\\s*(?:@\\w+(?:\\([^)]*\\))?\\s*)?([A-Za-z_][\\w.]*)");
    private static final Pattern FIELD_LINE_TYPE = Pattern.compile(
            "(?:private|protected|public)\\s+(?:final\\s+)?([A-Za-z_][\\w.]*)");
    private static final Pattern ENV_VAR = Pattern.compile("\\$\\{([A-Z0-9_]+)(?::([^}]*))?\\}");
    private static final Pattern EXAMPLE_KEY = Pattern.compile("^\\s*([A-Z0-9_]+)\\s*=");
    private static final Pattern COMPOSE_ENV_KEY = Pattern.compile("^\\s{6}([A-Z0-9_]+):\\s*(.*)$");

    /** One {@code ${key:default}} occurrence with the source-declared target type when resolvable. */
    record Placeholder(String key, String defaultValue, String fieldType, String file, int line) {
        boolean nestedDefault() {
            return defaultValue != null && defaultValue.contains("${");
        }
    }

    /** A {@code @ConfigurationProperties} class and the property paths bound by its fields. */
    record ConfigPropertiesClass(String prefix, Class<?> type, Set<String> propertyPaths) {
    }

    static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve(APP_YML))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("repository root not found");
    }

    static String read(Path rel) throws IOException {
        return Files.readString(repoRoot().resolve(rel), StandardCharsets.UTF_8);
    }

    static List<Path> listJavaFiles() throws IOException {
        List<Path> out = new ArrayList<>();
        try (var stream = Files.walk(repoRoot().resolve(MAIN_JAVA))) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(out::add);
        }
        return out;
    }

    /** Balanced-brace extraction of the inner content of {@code ${...}} at the given {@code ${} index. */
    private static String extractInner(String text, int start) {
        int depth = 0;
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start + 2, i);
                }
            }
        }
        return null;
    }

    /** Split {@code inner} on the first colon (URL defaults like {@code http://...} keep their tail). */
    private static String[] splitKeyDefault(String inner) {
        int colon = inner.indexOf(':');
        if (colon < 0) {
            return new String[]{inner.trim(), null};
        }
        return new String[]{inner.substring(0, colon).trim(), inner.substring(colon + 1)};
    }

    /** Resolve the declared target type on the annotation line, falling back to the next field line. */
    private static String resolveType(String[] lines, int idx) {
        String sameLine = lines[idx];
        Matcher m = SAME_LINE_TYPE.matcher(sameLine);
        if (m.find()) {
            return m.group(1);
        }
        for (int j = idx + 1; j < Math.min(lines.length, idx + 3); j++) {
            Matcher f = FIELD_LINE_TYPE.matcher(lines[j]);
            if (f.find()) {
                return f.group(1);
            }
        }
        return null; // method-level (@Scheduled fixedDelayString) or unresolved
    }

    /** All {@code @Value} / {@code @Scheduled} placeholders across the backend main source tree. */
    static List<Placeholder> scanPlaceholders() throws IOException {
        List<Placeholder> out = new ArrayList<>();
        for (Path file : listJavaFiles()) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            String[] lines = text.split("\r?\n");
            for (int i = 0; i < lines.length; i++) {
                if (!lines[i].contains("${")) {
                    continue;
                }
                Matcher pm = PLACEHOLDER.matcher(lines[i]);
                while (pm.find()) {
                    String inner = extractInner(lines[i], pm.start());
                    if (inner == null) {
                        continue;
                    }
                    String[] kv = splitKeyDefault(inner);
                    String type = VALUE_ANNOTATION.matcher(lines[i]).find()
                            ? resolveType(lines, i) : null;
                    out.add(new Placeholder(kv[0], kv[1], type,
                            repoRoot().relativize(file).toString(), i + 1));
                }
            }
        }
        return out;
    }

    /** Distinct {@code @Value} / scheduled placeholder keys. */
    static Set<String> placeholderKeys() throws IOException {
        Set<String> keys = new LinkedHashSet<>();
        for (Placeholder p : scanPlaceholders()) {
            keys.add(p.key());
        }
        return keys;
    }

    /** Reflectively collect every {@code @ConfigurationProperties} class and its bound field paths. */
    static List<ConfigPropertiesClass> scanConfigProperties() throws IOException {
        List<ConfigPropertiesClass> out = new ArrayList<>();
        for (Path file : listJavaFiles()) {
            String text = Files.readString(file, StandardCharsets.UTF_8);
            Matcher cm = CONFIG_PROPS.matcher(text);
            if (!cm.find()) {
                continue;
            }
            String prefix = cm.group(1);
            Matcher pm = PACKAGE.matcher(text);
            Matcher nm = CLASS_NAME.matcher(text);
            if (!pm.find() || !nm.find()) {
                continue;
            }
            String fqn = pm.group(1) + "." + nm.group(1);
            try {
                Class<?> type = Class.forName(fqn);
                Set<String> paths = new LinkedHashSet<>();
                collectFieldPaths(type, prefix, paths, new LinkedHashSet<>());
                out.add(new ConfigPropertiesClass(prefix, type, paths));
            } catch (ClassNotFoundException e) {
                throw new IOException("cannot load properties class " + fqn, e);
            }
        }
        return out;
    }

    private static void collectFieldPaths(Class<?> type, String prefix,
                                          Set<String> out, Set<Class<?>> seen) {
        if (!seen.add(type)) {
            return;
        }
        for (Field field : type.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            String path = prefix + "." + camelToKebab(field.getName());
            Class<?> ft = field.getType();
            boolean nested = ft.isMemberClass()
                    && ft.getEnclosingClass() != null
                    && !List.class.isAssignableFrom(ft)
                    && !Map.class.isAssignableFrom(ft)
                    && !Set.class.isAssignableFrom(ft);
            if (nested) {
                collectFieldPaths(ft, path, out, seen);
            } else {
                out.add(path);
            }
        }
    }

    static String camelToKebab(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
    }

    /** Load application.yml and flatten the scalar property tree to dotted kebab-case paths. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> flattenAppYml() throws IOException {
        Map<String, Object> flat = new LinkedHashMap<>();
        Object root = new Yaml().load(read(APP_YML));
        if (root instanceof Map<?, ?> map) {
            flattenMap((Map<String, Object>) map, "", flat);
        }
        return flat;
    }

    private static void flattenMap(Map<String, Object> map, String prefix, Map<String, Object> out) {
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                flattenMap((Map<String, Object>) nested, key, out);
            } else {
                out.put(key, value);
            }
        }
    }

    /** Environment variables referenced by application.yml, mapped to whether an app-side default exists. */
    static Map<String, Boolean> ymlEnvVars() throws IOException {
        Map<String, Boolean> out = new LinkedHashMap<>();
        String yml = read(APP_YML);
        Matcher m = ENV_VAR.matcher(yml);
        while (m.find()) {
            String name = m.group(1);
            boolean hasDefault = m.group(2) != null;
            out.merge(name, hasDefault, (a, b) -> a || b);
        }
        return out;
    }

    /** Keys listed in {@code .env.example} (commented-out lines excluded). */
    static Set<String> envExampleKeys() throws IOException {
        Set<String> out = new LinkedHashSet<>();
        for (String line : read(ENV_EXAMPLE).split("\r?\n")) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith("#")) {
                continue;
            }
            Matcher m = EXAMPLE_KEY.matcher(line);
            if (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }

    /** Keys injected into the compose {@code backend} service {@code environment:} block. */
    static Set<String> composeBackendEnvKeys() throws IOException {
        Set<String> out = new LinkedHashSet<>();
        boolean inBackend = false;
        boolean inEnv = false;
        for (String line : read(COMPOSE).split("\r?\n")) {
            if (line.matches("^  [A-Za-z0-9_-]+:\\s*$")) {
                inBackend = line.equals("  backend:");
                inEnv = false;
                continue;
            }
            if (!inBackend) {
                continue;
            }
            if (line.matches("^    environment:\\s*$")) {
                inEnv = true;
                continue;
            }
            if (inEnv && line.matches("^    \\S")) {
                inEnv = false;
            }
            if (inEnv) {
                Matcher m = COMPOSE_ENV_KEY.matcher(line);
                if (m.find()) {
                    out.add(m.group(1));
                }
            }
        }
        return out;
    }
}
