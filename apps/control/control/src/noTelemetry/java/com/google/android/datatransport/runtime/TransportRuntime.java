package com.google.android.datatransport.runtime;

import android.content.Context;
import com.google.android.datatransport.Encoding;
import com.google.android.datatransport.Event;
import com.google.android.datatransport.Transformer;
import com.google.android.datatransport.Transport;
import com.google.android.datatransport.TransportFactory;
import com.google.android.datatransport.TransportScheduleCallback;

/**
 * Stands in for Google's datatransport-runtime in a build for outside Play
 * (apps/control/control/build.gradle.kts, "No telemetry library"): every event is dropped.
 *
 * <p>MediaPipe Tasks builds a usage logger for every task and offers no way to turn it off. Its
 * whole use of the runtime is {@code RemoteLoggingClient}: {@link #initialize}, {@link
 * #getInstance}, {@link #newFactory}, {@code TransportFactory.getTransport} and {@code
 * Transport.send}. These are the signatures it links against, so a MediaPipe bump that calls
 * anything else fails with NoSuchMethodError or NoClassDefFoundError the first time a face task is
 * created. {@code ReleaseStackWalkerInstrumentedTest.mediaPipeUsageLoggingDoesNotThrow} makes that
 * call on the R8 build.
 */
public final class TransportRuntime {
    private static final TransportRuntime INSTANCE = new TransportRuntime();

    private TransportRuntime() {}

    public static void initialize(Context applicationContext) {}

    public static TransportRuntime getInstance() {
        return INSTANCE;
    }

    public TransportFactory newFactory(Destination destination) {
        return new TransportFactory() {
            @Override
            public <T> Transport<T> getTransport(
                    String name, Class<T> payloadType, Transformer<T, byte[]> payloadTransformer) {
                return new DroppingTransport<>();
            }

            @Override
            public <T> Transport<T> getTransport(
                    String name,
                    Class<T> payloadType,
                    Encoding payloadEncoding,
                    Transformer<T, byte[]> payloadTransformer) {
                return new DroppingTransport<>();
            }
        };
    }

    private static final class DroppingTransport<T> implements Transport<T> {
        @Override
        public void send(Event<T> event) {}

        @Override
        public void schedule(Event<T> event, TransportScheduleCallback callback) {
            // null = no error, the same answer the real runtime gives for an event it accepted.
            callback.onSchedule(null);
        }
    }
}
