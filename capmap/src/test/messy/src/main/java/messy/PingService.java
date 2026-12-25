package messy;
import org.springframework.stereotype.Service;
@Service class PingService extends PingGrpc.PingImplBase {
    @Override public void ping(PingGrpc.PingMsg m) { if (m.getText().isEmpty()) throw new IllegalArgumentException("Say something"); }
}
