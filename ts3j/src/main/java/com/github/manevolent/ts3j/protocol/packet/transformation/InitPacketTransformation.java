package com.github.manevolent.ts3j.protocol.packet.transformation;


import com.github.manevolent.ts3j.protocol.header.PacketHeader;
import com.github.manevolent.ts3j.util.Pair;

public class InitPacketTransformation extends PacketTransformation {
    private static final byte[] key =
            {0x63, 0x3A, 0x5C, 0x77, 0x69, 0x6E, 0x64, 0x6F, 0x77, 0x73, 0x5C, 0x73, 0x79, 0x73, 0x74, 0x65};

    private static final byte[] nonce =
            {0x6D, 0x5C, 0x66, 0x69, 0x72, 0x65, 0x77, 0x61, 0x6C, 0x6C, 0x33, 0x32, 0x2E, 0x63, 0x70, 0x6C};

    public InitPacketTransformation() {
        super(key, new byte[8]);
    }

    // TS3/TS6 bootstrap uses protocol-defined public constants, not a session key.
    // New Bouncy Castle versions forbid reinitializing an EAX encryptor with the
    // same key/nonce. Bootstrap packets must retain the legacy wire format until
    // secure parameters arrive; only this non-secret phase uses a fresh cipher.
    // Established sessions retain the library's nonce-reuse protection.
    @Override
    protected org.bouncycastle.crypto.modes.EAXBlockCipher encryptionCipher() {
        return newCipher();
    }

    @Override
    public Pair<byte[], byte[]> computeParameters(PacketHeader header) {
        return new Pair<>(key, nonce);
    }
}
