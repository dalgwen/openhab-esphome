package no.seime.openhab.binding.esphome.internal.audio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import io.esphome.api.*;
import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.audio.AudioException;
import org.openhab.core.audio.AudioFormat;
import org.openhab.core.audio.AudioSource;
import org.openhab.core.audio.AudioStream;
import org.openhab.core.audio.PipedAudioStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import no.seime.openhab.binding.esphome.internal.comm.ProtocolAPIError;
import no.seime.openhab.binding.esphome.internal.handler.ESPHomeHandler;

@NonNullByDefault
public class ESPHomeVoiceAssistantAudioSource implements AudioSource {

    private static final AudioFormat AUDIO_FORMAT = new AudioFormat(AudioFormat.CONTAINER_NONE,
            AudioFormat.CODEC_PCM_SIGNED, false, 16, null, 16000L, 1);

    private static final int MAX_TEMP_BUFFER_SIZE = 1024 * 1024; // 1MB max buffer

    private final Logger logger = LoggerFactory.getLogger(ESPHomeVoiceAssistantAudioSource.class);

    private final ESPHomeHandler handler;
    private final String id;
    private final String label;

    private final Object lock = new Object();

    private PipedAudioStream.Group streamGroup = PipedAudioStream.newGroup(AUDIO_FORMAT, 16 * 1024);
    private boolean subscribed;

    private final Delayer errorMessageDelayed = new Delayer(2, TimeUnit.SECONDS);
    private final Delayer noAudioDataReceivedMessageDelayed = new Delayer(5, TimeUnit.SECONDS, 10);

    private ByteArrayOutputStream tempAudioBuffer = new ByteArrayOutputStream();

    public ESPHomeVoiceAssistantAudioSource(ESPHomeHandler handler) {
        this.handler = handler;
        this.id = handler.getThing().getUID() + ":source:voice_assistant";
        String thingLabel = handler.getThing().getLabel() != null ? handler.getThing().getLabel()
                : handler.getThing().getUID().getId();
        this.label = "ESPHome " + thingLabel + " microphone";
    }

    @Override
    public String getId() {
        return id;
    }

    @Override
    public String getLabel(@Nullable Locale locale) {
        return label;
    }

    @Override
    public Set<AudioFormat> getSupportedFormats() {
        return Set.of(AUDIO_FORMAT);
    }

    @Override
    public AudioStream getInputStream(AudioFormat format) throws AudioException {
        if (!(AUDIO_FORMAT.isCompatible(format) || format.isCompatible(AUDIO_FORMAT))) {
            throw new AudioException("Unsupported ESPHome voice assistant input format requested");
        }

        try {
            synchronized (lock) {
                PipedAudioStream stream = streamGroup.getAudioStreamInGroup();
                stream.onClose(this::onStreamClosed);
                ensureSubscribed();
                return stream;
            }
        } catch (IOException | ProtocolAPIError e) {
            throw new AudioException("Failed to open ESPHome voice assistant audio stream", e);
        }
    }

    public void handleVoiceAssistantRequest(VoiceAssistantRequest request) {
        synchronized (lock) {
            if (!request.getStart()) {
                endSession();
                return;
            }

            if (streamGroup.isEmpty()) { // it may be opening right now, so we have to check later:
                errorMessageDelayed.delay(() -> {
                    try {
                        // declare error only if is still empty after some delay
                        if (streamGroup.isEmpty()) {
                            handler.sendMessage(VoiceAssistantResponse.newBuilder().setError(true).build());
                            handler.sendMessage(VoiceAssistantEventResponse.newBuilder().setEventType(VoiceAssistantEvent.VOICE_ASSISTANT_RUN_END).build());
                        }
                    } catch (ProtocolAPIError e) {
                        logger.debug("[{}] Failed to reject unsolicited voice assistant request", handler.getLogPrefix(),
                            e);
                    }
                });
                return;
            }

            try {
                // accept preemptively
                handler.sendMessage(VoiceAssistantResponse.newBuilder().setPort(0).setError(false).build());
            } catch (ProtocolAPIError e) {
                logger.debug("[{}] Failed to accept voice assistant request", handler.getLogPrefix(), e);
                endSession();
            }
        }
    }

    public void handleVoiceAssistantAudio(VoiceAssistantAudio audio) {
        synchronized (lock) {
            if (!audio.getData().isEmpty()) {
                noAudioDataReceivedMessageDelayed.delay(() -> {
                    logger.debug("[{}] No audio data received from ESPHome voice assistant in 5 seconds", handler.getLogPrefix());
                    endSession();
                });

                if (streamGroup.isEmpty()) {
                    // Store data in temporary buffer while waiting for consumer to connect
                    if (tempAudioBuffer.size() + audio.getData().size() <= MAX_TEMP_BUFFER_SIZE) {
                        try {
                            audio.getData().writeTo(tempAudioBuffer);
                        } catch (IOException e) {
                            logger.debug("[{}] Error writing to temporary audio buffer", handler.getLogPrefix(), e);
                            endSession();
                        }
                    } else {
                        logger.debug("[{}] Temporary audio buffer overflow, discarding buffer", handler.getLogPrefix());
                        tempAudioBuffer.reset();
                    }
                    return;
                }

                // Consumer is connected, flush temporary buffer first if it has data
                try {
                    if (tempAudioBuffer.size() > 0) {
                        streamGroup.write(tempAudioBuffer.toByteArray());
                        tempAudioBuffer.reset();
                    }
                    streamGroup.write(audio.getData().toByteArray());
                    streamGroup.flush();
                } catch (RuntimeException e) {
                    logger.debug("[{}] Error forwarding ESPHome voice assistant audio", handler.getLogPrefix(), e);
                    endSession();
                    return;
                }
            }

            if (audio.getEnd()) {
                endSession();
            }
        }
    }

    public void close() {
        synchronized (lock) {
            endSession();
            unsubscribe();
        }
    }

    private void ensureSubscribed() throws ProtocolAPIError {
        if (!subscribed) {
            handler.sendMessage(SubscribeVoiceAssistantRequest.newBuilder().setSubscribe(true)
                    .setFlags(1 /* VOICE_ASSISTANT_SUBSCRIBE_API_AUDIO */).build());
            subscribed = true;
        }
    }

    private void onStreamClosed() {
        synchronized (lock) {
            if (streamGroup.isEmpty()) {
                unsubscribe();
            }
        }
    }

    private void unsubscribe() {
        if (subscribed) {
            try {
                handler.sendMessage(SubscribeVoiceAssistantRequest.newBuilder().setSubscribe(false).build());
                handler.sendMessage(VoiceAssistantEventResponse.newBuilder().setEventType(VoiceAssistantEvent.VOICE_ASSISTANT_RUN_END).build());
            } catch (ProtocolAPIError e) {
                logger.debug("[{}] Failed to unsubscribe from ESPHome voice assistant audio", handler.getLogPrefix(),
                        e);
            }
            subscribed = false;
        }
    }

    private void endSession() {
        streamGroup.close();
        streamGroup = PipedAudioStream.newGroup(AUDIO_FORMAT, 16 * 1024);
        tempAudioBuffer.reset();
    }
}
