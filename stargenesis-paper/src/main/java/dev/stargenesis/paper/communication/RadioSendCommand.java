package dev.stargenesis.paper.communication;

import dev.stargenesis.design.Protocol;

import java.util.Map;
import java.util.UUID;

/** Parses the virtual radio send command without touching player or persistent state. */
record RadioSendCommand(Protocol protocol, UUID recipient, int sequence, Map<String, String> payload) {
    RadioSendCommand { payload = Map.copyOf(payload); }

    static RadioSendCommand parse(String[] args) {
        return parse(args, RadioDefinitions.builtins());
    }

    static RadioSendCommand parse(String[] args, RadioDefinitions definitions) {
        if (args.length > 1 && args[1].equals("fields")) return fields(args, definitions);
        boolean radioMessage = args.length == 5;
        if (!radioMessage && args.length != 7)
            throw new IllegalArgumentException("用法：/genesis radio send <recipient> <sequence> <channel> <value> | send contract <recipient> <sequence> <contract> <action> <units>");
        int offset = radioMessage ? 0 : 1;
        Protocol protocol = radioMessage ? definitions.radio() : definitions.protocol(args[1]);
        UUID recipient = UUID.fromString(args[1 + offset]);
        if (!recipient.toString().equals(args[1 + offset])) throw new IllegalArgumentException("UUID 必须为规范小写格式");
        int sequence = Integer.parseInt(args[2 + offset]);
        Map<String, String> payload;
        if (radioMessage) {
            payload = Map.of("sequence", Integer.toString(sequence), "channel", args[3], "value", args[4]);
        } else {
            if (!protocol.equals(definitions.service()))
                throw new IllegalArgumentException("该发送格式用于当前契约协议");
            payload = Map.of("contract", args[4], "action", args[5], "units", args[6]);
        }
        return new RadioSendCommand(protocol, recipient, sequence, payload);
    }

    private static RadioSendCommand fields(String[] args, RadioDefinitions definitions) {
        if (args.length < 5 || args.length > 37)
            throw new IllegalArgumentException("用法：/genesis radio send fields <protocol ID|contract> <recipient UUID> <sequence> [field=value ...]（最多32字段）");
        for (String arg : args) if (arg == null || arg.length() > 256) throw new IllegalArgumentException("无线参数过长");
        Protocol protocol = definitions.protocol(args[2]);
        UUID recipient = UUID.fromString(args[3]);
        if (!recipient.toString().equals(args[3])) throw new IllegalArgumentException("UUID 必须为规范小写格式");
        int sequence = Integer.parseInt(args[4]);
        if (sequence < 0) throw new IllegalArgumentException("sequence 必须非负");
        Map<String, String> payload = new java.util.TreeMap<>();
        for (int i = 5; i < args.length; i++) {
            int separator = args[i].indexOf('=');
            if (separator <= 0 || separator == args[i].length() - 1 || args[i].indexOf('=', separator + 1) >= 0
                    || payload.putIfAbsent(args[i].substring(0, separator), args[i].substring(separator + 1)) != null)
                throw new IllegalArgumentException("字段必须为不重复的 field=value");
        }
        // The service validates names, types, required fields and UTF-8 payload bytes before any state change.
        return new RadioSendCommand(protocol, recipient, sequence, payload);
    }
}
