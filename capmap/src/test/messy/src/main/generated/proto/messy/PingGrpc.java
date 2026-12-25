package messy;
/** What protoc writes, in short. */
class PingGrpc {
    static abstract class PingImplBase { public void ping(PingMsg m) { throw new UnsupportedOperationException("not implemented"); } }
    static class PingMsg { String text = ""; String getText() { if (text == null) throw new IllegalStateException("no text"); return text; } }
}
