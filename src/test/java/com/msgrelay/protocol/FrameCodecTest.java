package com.msgrelay.protocol;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Simply checks the frame encoding/decoding for correctness.
 */
class FrameCodecTest {

    @ParameterizedTest(name = "decode: {0}")
    @MethodSource("validLines")
    void decodesValidLine(String line, Frame expected) {
        assertEquals(expected, FrameCodec.decode(line));
    }

    static Stream<Arguments> validLines() {
        return Stream.of(
                arguments("REGISTER clientA", new RegisterFrame("clientA")),
                arguments("REGISTERED clientA", new RegisteredFrame("clientA")),
                arguments("SEND msg123 clientB hello there friend",
                        new SendFrame("msg123", "clientB", "hello there friend")),
                arguments("SEND_ACCEPTED msg123", new SendAcceptedFrame("msg123")),
                arguments("SEND_REJECTED msg123 MAILBOX_FULL",
                        new SendRejectedFrame("msg123", "MAILBOX_FULL")),
                arguments("DELIVER msg123 clientA hello there friend",
                        new DeliverFrame("msg123", "clientA", "hello there friend")),
                arguments("DELIVER_ACK msg123", new DeliverAckFrame("msg123")),
                arguments("ERROR PROTOCOL_VIOLATION first frame must be REGISTER",
                        new ErrorFrame("PROTOCOL_VIOLATION", "first frame must be REGISTER"))
        );
    }

    @ParameterizedTest(name = "encode: {0}")
    @MethodSource("validFrames")
    void encodesValidFrame(Frame frame, String expectedLine) {
        assertEquals(expectedLine, FrameCodec.encode(frame));
    }

    static Stream<Arguments> validFrames() {
        return Stream.of(
                arguments(new RegisterFrame("clientA"), "REGISTER clientA"),
                arguments(new SendFrame("msg123", "clientB", "hello there friend"),
                        "SEND msg123 clientB hello there friend"),
                arguments(new SendRejectedFrame("msg123", "MAILBOX_FULL"),
                        "SEND_REJECTED msg123 MAILBOX_FULL")
        );
    }

    @Test
    void rejectsSendMissingMessageId() {
        FrameDecodeException ex = assertThrows(FrameDecodeException.class,
                () -> FrameCodec.decode("SEND clientB hello"));
        assertTrue(ex.getMessage().contains("SEND"));
    }

    @Test
    void rejectsUnrecognizedOpcode() {
        assertThrows(FrameDecodeException.class, () -> FrameCodec.decode("FOOBAR clientA"));
    }

    @Test
    void roundTripsSend() {
        SendFrame original = new SendFrame("msg1", "clientB", "payload with spaces");
        String encoded = FrameCodec.encode(original);
        assertEquals(original, FrameCodec.decode(encoded));
    }
}
