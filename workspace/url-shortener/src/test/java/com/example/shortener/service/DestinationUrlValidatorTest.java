package com.example.shortener.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DestinationUrlValidatorTest {
    @Test
    void acceptsAbsoluteHttpAndHttpsUrls() {
        assertDoesNotThrow(() -> DestinationUrlValidator.validate("https://example.com/path?q=value"));
        assertDoesNotThrow(() -> DestinationUrlValidator.validate("http://example.com:8080/"));
    }

    @Test
    void rejectsNullBlankAndMalformedUrls() {
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate(null));
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("  "));
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("not a URL"));
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("https://"));
    }

    @Test
    void rejectsSchemesOtherThanHttpAndHttps() {
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("javascript:alert(1)"));
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("file:///etc/passwd"));
        assertThrows(IllegalArgumentException.class, () -> DestinationUrlValidator.validate("ftp://example.com/file"));
    }

    @Test
    void rejectsUserInfoAndControlCharacters() {
        assertThrows(IllegalArgumentException.class,
                () -> DestinationUrlValidator.validate("https://user:password@example.com/"));
        assertThrows(IllegalArgumentException.class,
                () -> DestinationUrlValidator.validate("https://example.com/\r\nLocation: https://evil.example"));
    }
}
