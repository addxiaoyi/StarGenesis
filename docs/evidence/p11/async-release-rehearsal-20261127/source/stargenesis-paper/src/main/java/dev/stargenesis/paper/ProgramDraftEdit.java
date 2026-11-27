package dev.stargenesis.paper;

import dev.stargenesis.design.ProgramEditorSession;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded declarative edits; values are checked by the same typed graph semantics as saved designs. */
record ProgramDraftEdit(String nodeId, Map<String, String> parameters, List<String> inputs, boolean rewiring) {
    ProgramDraftEdit {
        parameters = Map.copyOf(parameters);
        inputs = List.copyOf(inputs);
    }

    static ProgramDraftEdit parse(String[] args) {
        if (args.length < 3) throw new IllegalArgumentException(usage());
        if (args[1].equalsIgnoreCase("params")) {
            if (args.length < 4 || args.length > 19) throw new IllegalArgumentException(usage());
            Map<String, String> parameters = new LinkedHashMap<>();
            for (int i = 3; i < args.length; i++) {
                int separator = args[i].indexOf('=');
                if (separator <= 0 || separator == args[i].length() - 1
                        || parameters.putIfAbsent(args[i].substring(0, separator), args[i].substring(separator + 1)) != null)
                    throw new IllegalArgumentException("参数必须为不重复的 key=value。");
            }
            return new ProgramDraftEdit(args[2], parameters, List.of(), false);
        }
        if (args[1].equalsIgnoreCase("inputs") && args.length <= 5)
            return new ProgramDraftEdit(args[2], Map.of(), Arrays.asList(Arrays.copyOfRange(args, 3, args.length)), true);
        throw new IllegalArgumentException(usage());
    }

    void apply(ProgramEditorSession session) {
        if (rewiring) session.replaceInputs(nodeId, inputs);
        else session.updateParameters(nodeId, parameters);
    }

    static String usage() {
        return "用法：/genesis program params <节点> <参数=值>... 或 /genesis program inputs <节点> [输入节点...]";
    }
}
