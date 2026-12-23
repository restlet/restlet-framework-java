/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.engine.local;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.LocalReference;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.service.MetadataService;

/**
 * Unit tests for {@link EntityClientHelper}.
 *
 * @author Thierry Boileau
 */
class EntityClientHelperTestCase {

    /** Minimal concrete subclass to expose the protected method under test. */
    private static class TestableEntityClientHelper extends EntityClientHelper {
        TestableEntityClientHelper() {
            super(null);
        }

        @Override
        public Entity getEntity(String path) {
            return null;
        }
    }

    private TestableEntityClientHelper helper;

    @BeforeEach
    void setUp() {
        helper = new TestableEntityClientHelper();
    }

    /**
     * When encoded and decoded names are identical plain strings, the encoded name is returned
     * as-is.
     */
    @Test
    void testExactPlainMatch() {
        assertEquals("file.txt", helper.getReencodedVariantEntityName("file.txt", "file.txt"));
    }

    /**
     * When the encoded name contains a percent-encoded character that matches the decoded variant,
     * the encoding is preserved.
     */
    @ParameterizedTest
    @CsvSource({"file%20name.txt", "file+name.txt"})
    void testEncodedNameSameDecodedVariant(final String encodedName) {
        assertEquals(
                encodedName, helper.getReencodedVariantEntityName(encodedName, "file name.txt"));
    }

    /**
     * When the variant shares the base name but has a different extension, the extension is taken
     * from the decoded variant.
     */
    @Test
    void testDifferentExtension() {
        assertEquals("file.json", helper.getReencodedVariantEntityName("file.txt", "file.json"));
    }

    /** Combination: percent-encoded base name with a variant using a different extension. */
    @Test
    void testEncodedNameDifferentExtension() {
        assertEquals(
                "file%20name.json",
                helper.getReencodedVariantEntityName("file%20name.txt", "file name.json"));
    }

    /** When there is no common prefix at all, the full decoded variant name is returned. */
    @Test
    void testNoCommonPrefix() {
        assertEquals("xyz.txt", helper.getReencodedVariantEntityName("abc.txt", "xyz.txt"));
    }

    /**
     * When the decoded variant name is a prefix of the full encoded name, only the matched encoded
     * prefix is returned.
     */
    @Test
    void testDecodedVariantIsPrefixOfEncoded() {
        assertEquals("filename", helper.getReencodedVariantEntityName("filename.txt", "filename"));
    }

    /**
     * Sends a GET request for the given file to a file client whose default language is not set.
     *
     * @param file The requested file.
     * @param callerNegotiates The value of the {@link
     *     EntityClientHelper#ATTRIBUTE_CALLER_NEGOTIATES} attribute, or null to leave it unset.
     * @return The response.
     */
    private static Response get(Path file, Boolean callerNegotiates) {
        MetadataService metadataService = new MetadataService();
        metadataService.setDefaultLanguage(null);
        FileClientHelper fileClient =
                new FileClientHelper(null) {
                    @Override
                    public MetadataService getMetadataService() {
                        return metadataService;
                    }
                };

        Request request =
                new Request(Method.GET, LocalReference.createFileReference(file.toFile()));
        if (callerNegotiates != null) {
            request.getAttributes()
                    .put(EntityClientHelper.ATTRIBUTE_CALLER_NEGOTIATES, callerNegotiates);
        }
        Response response = new Response(request);
        fileClient.handle(request, response);
        return response;
    }

    /** Without the attribute, an incomplete name is answered with one of its variants. */
    @ParameterizedTest
    @CsvSource(
            value = {"null", "false"},
            nullValues = "null")
    void testIncompleteNameAnsweredWithAVariant(Boolean callerNegotiates, @TempDir Path directory)
            throws IOException {
        Files.writeString(directory.resolve("test.fr.txt"), "fr");
        Files.writeString(directory.resolve("test.es.txt"), "es");

        Response response = get(directory.resolve("test.txt"), callerNegotiates);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertTrue(Set.of("fr", "es").contains(response.getEntityAsText()));
    }

    /**
     * With the attribute, an incomplete name with several variants is not found, so that the caller
     * negotiates. Issue #908.
     */
    @Test
    void testIncompleteNameWithSeveralVariantsLeftToTheCaller(@TempDir Path directory)
            throws IOException {
        Files.writeString(directory.resolve("test.fr.txt"), "fr");
        Files.writeString(directory.resolve("test.es.txt"), "es");
        Files.writeString(directory.resolve("test.fr.html"), "<p>fr</p>");

        assertEquals(
                Status.CLIENT_ERROR_NOT_FOUND,
                get(directory.resolve("test.txt"), true).getStatus());
        assertEquals(
                Status.CLIENT_ERROR_NOT_FOUND, get(directory.resolve("test.fr"), true).getStatus());

        // A name matching a single variant keeps the former lookup.
        Response response = get(directory.resolve("test.html"), true);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("<p>fr</p>", response.getEntityAsText());

        // A complete name is answered with its file.
        response = get(directory.resolve("test.fr.txt"), true);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("fr", response.getEntityAsText());

        // A directory is still listed.
        assertEquals(Status.SUCCESS_OK, get(directory, true).getStatus());
    }
}
