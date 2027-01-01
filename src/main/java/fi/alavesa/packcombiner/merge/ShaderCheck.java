package fi.alavesa.packcombiner.merge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A static check of the merged core shaders: every {@code #include <ns:file>} must exist in the pack, and every function a
 * plugin's marker block calls must be declared (with the same number of parameters) in the shader itself or in a file it
 * includes. A core shader that does not compile makes the client drop every server pack, so a hook whose include drifted
 * from its call site (five plugins carry copies of CCTV's include, and they differ by version) is reported loudly.
 */
public final class ShaderCheck {
    private ShaderCheck() { }

    private static final Pattern INCLUDE = Pattern.compile("#\\s*(?:include|moj_import)\\s*<([a-z0-9_.-]+):([^>]+)>");
    private static final Pattern CALL = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\s*\\(");
    private static final Set<String> BUILTIN = Set.of("vec2", "vec3", "vec4", "ivec2", "ivec3", "ivec4", "uvec2", "uvec3", "uvec4", "bvec2", "bvec3", "bvec4", "mat2", "mat3", "mat4", "float", "int", "uint", "bool", "if", "for", "while", "switch", "return",
        "texture", "textureLod", "texelFetch", "textureSize", "mix", "clamp", "min", "max", "abs", "floor", "ceil", "fract", "sin", "cos", "tan", "asin", "acos", "atan", "pow", "length", "distance", "normalize", "dot", "cross", "smoothstep", "step", "round", "sqrt",
        "exp", "exp2", "log", "log2", "sign", "mod", "reflect", "refract", "inversesqrt", "transpose", "inverse", "determinant", "trunc", "isnan", "isinf", "lessThan", "greaterThan", "equal", "notEqual", "any", "all", "not", "discard", "main", "defined", "fwidth", "dFdx", "dFdy", "floatBitsToInt", "intBitsToFloat", "radians", "degrees", "roundEven", "sinh", "cosh", "tanh", "outerProduct", "bitfieldExtract", "packUnorm4x8", "unpackUnorm4x8");

    /** Problems of one merged pack, each a full sentence; empty when every include and hook call lines up. */
    public static List<String> check(Map<String, byte[]> files) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, byte[]> e : files.entrySet()) {
            String path = e.getKey();
            if (!path.startsWith("assets/minecraft/shaders/core/") || !(path.endsWith(".vsh") || path.endsWith(".fsh"))) continue;
            String text = new String(e.getValue(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            Set<String> seen = new HashSet<>();
            StringBuilder visible = new StringBuilder(text);   // the shader plus everything it includes, for declarations
            collect(path, text, files, seen, visible, problems);
            if (!ShaderMerge.hasMarkers(text)) continue;
            ShaderMerge.Parsed parsed;
            try { parsed = ShaderMerge.parse(text); } catch (IllegalArgumentException ex) { problems.add(path + ": " + ex.getMessage()); continue; }
            String all = visible.toString();
            for (ShaderMerge.Block b : parsed.blocks()) {
                for (String line : b.lines()) {
                    String l = line.strip();
                    if (l.startsWith("//") || l.startsWith("#")) continue;
                    Matcher m = CALL.matcher(l);
                    while (m.find()) {
                        String name = m.group(1);
                        if (BUILTIN.contains(name) || name.startsWith("gl_")) continue;
                        int args = countArgs(l, m.end());
                        if (args < 0) continue;   // the call continues on the next line: not checked
                        List<Integer> arities = declaredArities(all, name);
                        if (arities.isEmpty()) problems.add(path + ": the " + b.name() + " block calls " + name + "() but no shader or include declares it (its include drifted or is missing)");
                        else if (!arities.contains(args)) problems.add(path + ": the " + b.name() + " block calls " + name + "() with " + args + " argument(s), the include declares " + arities + " parameter(s)");
                    }
                }
            }
        }
        return problems;
    }

    private static void collect(String origin, String text, Map<String, byte[]> files, Set<String> seen, StringBuilder visible, List<String> problems) {
        Matcher m = INCLUDE.matcher(text);
        while (m.find()) {
            String ns = m.group(1), file = m.group(2);
            if (ns.equals("minecraft")) continue;
            String target = "assets/" + ns + "/shaders/include/" + file;
            byte[] data = files.get(target);
            if (data == null) { if (!problems.contains(origin + ": #include <" + ns + ":" + file + "> does not exist in the pack")) problems.add(origin + ": #include <" + ns + ":" + file + "> does not exist in the pack"); continue; }
            if (!seen.add(target)) continue;
            String t = new String(data, StandardCharsets.UTF_8).replace("\r\n", "\n");
            visible.append('\n').append(t);
            collect(target, t, files, seen, visible, problems);
        }
    }

    /** Number of arguments of the call whose '(' is just before {@code from}; -1 when the closing ')' is not on this line. */
    static int countArgs(String line, int from) {
        int depth = 1, args = 0;
        boolean any = false;
        for (int i = from; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') { depth--; if (depth == 0) return any ? args + 1 : 0; }
            else if (c == ',' && depth == 1) args++;
            else if (!Character.isWhitespace(c)) any = true;
        }
        return -1;
    }

    private static List<Integer> declaredArities(String text, String name) {
        List<Integer> out = new ArrayList<>();
        Matcher m = Pattern.compile("(?:\\b(?:void|float|int|uint|bool|[iub]?vec[234]|mat[234](?:x[234])?)\\s+|#\\s*define\\s+)" + Pattern.quote(name) + "\\s*\\(([^)]*)\\)").matcher(text);
        while (m.find()) {
            String p = m.group(1).strip();
            out.add(p.isEmpty() || p.equals("void") ? 0 : p.split(",", -1).length);
        }
        return out;
    }
}
