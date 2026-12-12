package com.urlshortener.service;

import com.urlshortener.cache.UrlCache;
import com.urlshortener.store.SqliteUrlRepository;
import com.urlshortener.store.SqliteUrlRepository.DuplicateCodeException;
import com.urlshortener.store.SqliteUrlRepository.StorageException;

import java.net.URI;
import java.security.SecureRandom;
import java.util.Optional;

/** Business operations for URL creation, redirects, and click statistics. */
public final class UrlService {
    private static final String BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final int CODE_LENGTH = 8;
    private static final int MAX_CREATION_ATTEMPTS = 8;
    private static final int MAX_DESTINATION_LENGTH = 2_048;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record CreatedUrl(String shortCode, String shortUrl) { }
    public record ClickStats(String shortCode, long totalClicks) { }

    private final SqliteUrlRepository repository;
    private final UrlCache cache;
    private final String publicBaseUrl;

    public UrlService(SqliteUrlRepository repository, UrlCache cache, String publicBaseUrl) {
        this.repository = repository;
        this.cache = cache;
        this.publicBaseUrl = publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1) : publicBaseUrl;
    }

    public CreatedUrl createUrl(String destinationUrl) {
        validateDestination(destinationUrl);
        for (int attempt = 0; attempt < MAX_CREATION_ATTEMPTS; attempt++) {
            String code = generateCode();
            try {
                repository.insert(code, destinationUrl);
                try { cache.put(code, destinationUrl); } catch (RuntimeException ignored) { /* Cache is optional. */ }
                return new CreatedUrl(code, publicBaseUrl + "/" + code);
            } catch (DuplicateCodeException collision) {
                // The database uniqueness constraint is authoritative; retry only collisions.
            }
        }
        throw new StorageException("Unable to allocate a unique short code", new IllegalStateException("Collision retry limit exhausted"));
    }

    /** A successful result is returned only after the click increment has committed. */
    public Optional<String> redirect(String shortCode) {
        validateCode(shortCode);
        Optional<String> destination;
        try { destination = cache.get(shortCode); }
        catch (RuntimeException cacheFailure) { destination = Optional.empty(); }
        if (destination.isEmpty()) {
            destination = repository.findDestination(shortCode);
            destination.ifPresent(value -> {
                try { cache.put(shortCode, value); } catch (RuntimeException ignored) { /* Continue with SQLite. */ }
            });
        }
        if (destination.isEmpty()) return Optional.empty();
        if (!repository.incrementClicks(shortCode)) return Optional.empty();
        return destination;
    }

    public Optional<ClickStats> getStats(String shortCode) {
        validateCode(shortCode);
        return repository.findStats(shortCode).map(row -> new ClickStats(row.shortCode(), row.totalClicks()));
    }

    public static void validateDestination(String destinationUrl) {
        if (destinationUrl == null || destinationUrl.isBlank() || destinationUrl.length() > MAX_DESTINATION_LENGTH) {
            throw new IllegalArgumentException("destinationUrl must be between 1 and 2048 characters");
        }
        for (int i = 0; i < destinationUrl.length(); i++) {
            if (Character.isISOControl(destinationUrl.charAt(i))) throw new IllegalArgumentException("Destination URL contains control characters");
        }
        try {
            URI uri = URI.create(destinationUrl);
            String scheme = uri.getScheme();
            if (!uri.isAbsolute() || uri.getHost() == null || uri.getRawUserInfo() != null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException("destinationUrl must be an absolute HTTP(S) URL with a host and no user information");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("destinationUrl must be a valid absolute HTTP(S) URL", ex);
        }
    }

    public static boolean isValidCode(String code) {
        return code != null && code.matches("[A-Za-z0-9]{8}");
    }

    private static void validateCode(String code) {
        if (!isValidCode(code)) throw new IllegalArgumentException("Invalid short code");
    }

    private static String generateCode() {
        char[] code = new char[CODE_LENGTH];
        for (int i = 0; i < code.length; i++) code[i] = BASE62.charAt(RANDOM.nextInt(BASE62.length()));
        return new String(code);
    }
}
