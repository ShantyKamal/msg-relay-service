package com.msgrelay.protocol;

/**
 * Pure line <-> Frame conversion, see APPROACH.md protocol section for details.
 * Fields are split by whitespace character.
 */
public final class FrameCodec {

    private FrameCodec() {
    }

    public static Frame decode(String line) {
        String opcode = extractOpcode(line);
        return switch (opcode) {
            case "REGISTER" -> new RegisterFrame(splitFields(line, 2, "REGISTER")[1]);
            case "REGISTERED" -> new RegisteredFrame(splitFields(line, 2, "REGISTERED")[1]);
            case "SEND" -> {
                String[] f = splitFields(line, 4, "SEND");
                yield new SendFrame(f[1], f[2], f[3]);
            }
            case "SEND_ACCEPTED" -> new SendAcceptedFrame(splitFields(line, 2, "SEND_ACCEPTED")[1]);
            case "SEND_REJECTED" -> {
                String[] f = splitFields(line, 3, "SEND_REJECTED");
                yield new SendRejectedFrame(f[1], f[2]);
            }
            case "DELIVER" -> {
                String[] f = splitFields(line, 4, "DELIVER");
                yield new DeliverFrame(f[1], f[2], f[3]);
            }
            case "DELIVER_ACK" -> new DeliverAckFrame(splitFields(line, 2, "DELIVER_ACK")[1]);
            case "ERROR" -> {
                String[] f = splitFields(line, 3, "ERROR");
                yield new ErrorFrame(f[1], f[2]);
            }
            default -> throw new FrameDecodeException("unrecognized opcode: " + opcode);
        };
    }

    public static String encode(Frame frame) {
        return switch (frame) {
            case RegisterFrame f -> "REGISTER " + f.clientId();
            case RegisteredFrame f -> "REGISTERED " + f.clientId();
            case SendFrame f -> "SEND " + f.messageId() + " " + f.recipientId() + " " + f.payload();
            case SendAcceptedFrame f -> "SEND_ACCEPTED " + f.messageId();
            case SendRejectedFrame f -> "SEND_REJECTED " + f.messageId() + " " + f.reason();
            case DeliverFrame f -> "DELIVER " + f.messageId() + " " + f.senderId() + " " + f.payload();
            case DeliverAckFrame f -> "DELIVER_ACK " + f.messageId();
            case ErrorFrame f -> "ERROR " + f.code() + " " + f.message();
        };
    }

    private static String extractOpcode(String line) {
        int spaceIndex = line.indexOf(' ');
        return spaceIndex == -1 ? line : line.substring(0, spaceIndex);
    }

    private static String[] splitFields(String line, int n, String opcode) {
        String[] fields = line.split(" ", n);
        if (fields.length != n) {
            throw new FrameDecodeException(
                    "Expected " + n + " fields for " + opcode + ", got " + fields.length);
        }
        return fields;
    }
}
