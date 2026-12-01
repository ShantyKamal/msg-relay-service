package com.msgrelay.protocol;

public sealed interface Frame
        permits RegisterFrame, RegisteredFrame, SendFrame, SendAcceptedFrame, SendRejectedFrame,
                DeliverFrame, DeliverAckFrame, ErrorFrame {
}
