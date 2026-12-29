package org.microg.wearable;

import org.microg.wearable.proto.MessagePiece;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

// same 4 byte len + MessagePiece framing as the tcp one, just over whatever pipe (rfcomm lol)
public class StreamWearableConnection extends WearableConnection {
    private static final int MAX_PIECE_SIZE = 20 * 1024 * 1024;
    private final Closeable closeable;
    private final DataInputStream is;
    private final DataOutputStream os;

    public StreamWearableConnection(InputStream in, OutputStream out, Closeable closeable, Listener listener) {
        super(listener);
        this.closeable = closeable;
        this.is = new DataInputStream(in);
        this.os = new DataOutputStream(out);
    }

    @Override
    protected void writeMessagePiece(MessagePiece piece) throws IOException {
        byte[] bytes = MessagePiece.ADAPTER.encode(piece);
        synchronized (os) {
            os.writeInt(bytes.length);
            os.write(bytes);
            os.flush();
        }
    }

    @Override
    protected MessagePiece readMessagePiece() throws IOException {
        int len = is.readInt();
        if (len < 0 || len > MAX_PIECE_SIZE) {
            throw new IOException("Piece size " + len + " is bogus");
        }
        byte[] bytes = new byte[len];
        is.readFully(bytes);
        return MessagePiece.ADAPTER.decode(bytes);
    }

    @Override
    public void close() throws IOException {
        closeable.close();
    }
}
