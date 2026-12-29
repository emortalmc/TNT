package dev.emortal.tnt.core.format;

/** The file is not a valid TNT world */
public final class CorruptWorldException extends RuntimeException {
    public CorruptWorldException(String message) {
        super(message);
    }

    public CorruptWorldException(String message, Throwable cause) {
        super(message, cause);
    }
}
