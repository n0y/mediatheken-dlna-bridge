package de.corelogics.mediaview.service.playback.prefetched.downloader;

import lombok.Getter;

/**
 * Thrown if the upstream resource isn't a plain media file, but e.g. a HLS or DASH playlist, which can't be cached by byte ranges.
 */
@Getter
public class ContentTypeUncachableException extends Exception {
    private final String contentType;

    public ContentTypeUncachableException(String url, String contentType) {
        super(String.format("Content type [%s] at [%s] can't be cached", contentType, url));
        this.contentType = contentType;
    }
}
