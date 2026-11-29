/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.data;

import java.util.Objects;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.representation.RepresentationInfo;

/**
 * Validation tag equivalent to an HTTP entity tag (E-Tag). A strong entity tag may be shared by two
 * entities of a resource only if they are equivalent by octet equality.<br>
 * <br>
 * A weak entity tag may be shared by two entities of a resource only if the entities are equivalent
 * and could be substituted for each other with no significant change in semantics."
 *
 * @see RepresentationInfo#getTag()
 * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec3.html#sec3.11">HTTP Entity
 *     Tags</a>
 * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec13.html#sec13.3.2">HTTP Entity Tag
 *     Cache Validators</a>
 * @author Jerome Louvel
 */
public final class Tag {
    /** Tag matching any other tag used in call's condition data. */
    public static final Tag ALL = Tag.parse("*");

    /**
     * Parses a tag formatted as defined by the HTTP standard.
     *
     * @param httpTag The HTTP tag string; if it starts with 'W/' the tag will be marked as weak and
     *     the data following the 'W/' used as the tag; otherwise it should be surrounded with
     *     quotes (e.g., "sometag").
     * @return A new tag instance.
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec3.html#sec3.11">HTTP Entity
     *     Tags</a>
     */
    public static Tag parse(String httpTag) {
        Tag result = null;
        boolean weak = false;
        String httpTagCopy = httpTag;

        if (httpTagCopy.startsWith("W/")) {
            weak = true;
            httpTagCopy = httpTagCopy.substring(2);
        }

        if (httpTagCopy.startsWith("\"") && httpTagCopy.endsWith("\"")) {
            result = new Tag(httpTagCopy.substring(1, httpTagCopy.length() - 1), weak);
        } else if (httpTagCopy.equals("*")) {
            result = new Tag("*", weak);
        } else {
            Context.getCurrentLogger()
                    .log(Level.WARNING, "Invalid tag format detected: {0}", httpTagCopy);
        }

        return result;
    }

    /**
     * Creates a strong tag: two representations with the same strong tag are identical byte for
     * byte.
     *
     * @param opaqueTag The tag value.
     * @return A new strong tag.
     */
    public static Tag strong(String opaqueTag) {
        return new Tag(opaqueTag, false);
    }

    /**
     * Creates a weak tag: two representations with the same weak tag are only semantically
     * equivalent. A weak tag never matches an "If-Match" or "If-Range" condition.
     *
     * @param opaqueTag The tag value.
     * @return A new weak tag.
     */
    public static Tag weak(String opaqueTag) {
        return new Tag(opaqueTag, true);
    }

    /** The name. */
    private final String name;

    /** The tag weakness. */
    private final boolean weak;

    /**
     * Default constructor. The opaque tag is set to null, and the tag is strong (RFC 9110 section
     * 8.8.3: an entity tag is strong unless it carries the "W/" prefix).
     */
    public Tag() {
        this(null, false);
    }

    /**
     * Constructor of strong tags. Use {@link #Tag(String, boolean)} or {@link #weak(String)} to
     * create a weak tag.<br>
     * <br>
     * Note that before Restlet 3.0, this constructor created a <b>weak</b> tag, which never matches
     * an "If-Match" or "If-Range" condition (strong comparison).
     *
     * @param opaqueTag The tag value.
     */
    public Tag(String opaqueTag) {
        this(opaqueTag, false);
    }

    /**
     * Constructor.
     *
     * @param opaqueTag The tag value.
     * @param weak The weakness indicator.
     */
    public Tag(final String opaqueTag, boolean weak) {
        this.name = opaqueTag;
        this.weak = weak;
    }

    /**
     * Indicates if both tags are equal: same opaque tag and same weakness, consistently with {@link
     * #hashCode()}. To compare the tags of a conditional request, use {@link #strongMatch(Tag)} or
     * {@link #weakMatch(Tag)}.
     *
     * @param obj The object to compare to.
     * @return True if both tags have the same name and the same weakness.
     */
    @Override
    public boolean equals(final Object obj) {
        if (obj == this) {
            return true;
        }
        if (!(obj instanceof Tag that)) {
            return false;
        }
        return Objects.equals(getName(), that.getName()) && isWeak() == that.isWeak();
    }

    /**
     * Indicates if this tag matches another one with the strong comparison function: both tags must
     * be strong and have the same opaque tag. It is the comparison required for "If-Match" and
     * "If-Range".
     *
     * @param other The tag to compare to.
     * @return True if both tags are strong and have the same name.
     * @see <a href="https://www.rfc-editor.org/rfc/rfc9110#section-8.8.3.2">RFC 9110, section
     *     8.8.3.2</a>
     */
    public boolean strongMatch(Tag other) {
        return other != null
                && !isWeak()
                && !other.isWeak()
                && Objects.equals(getName(), other.getName());
    }

    /**
     * Indicates if this tag matches another one with the weak comparison function: both tags must
     * have the same opaque tag, whether they are weak or strong. It is the comparison required for
     * "If-None-Match".
     *
     * @param other The tag to compare to.
     * @return True if both tags have the same name.
     * @see <a href="https://www.rfc-editor.org/rfc/rfc9110#section-8.8.3.2">RFC 9110, section
     *     8.8.3.2</a>
     */
    public boolean weakMatch(Tag other) {
        return other != null && Objects.equals(getName(), other.getName());
    }

    /**
     * Returns tag formatted as an HTTP tag string.
     *
     * @return The formatted HTTP tag string.
     * @see <a href= "http://www.w3.org/Protocols/rfc2616/rfc2616-sec3.html#sec3.11">HTTP Entity
     *     Tags</a>
     */
    public String format() {
        if ("*".equals(getName())) {
            return "*";
        }

        final StringBuilder sb = new StringBuilder();
        if (isWeak()) {
            sb.append("W/");
        }
        return sb.append('"').append(getName()).append('"').toString();
    }

    /**
     * Returns the name, corresponding to an HTTP opaque tag value.
     *
     * @return The name, corresponding to an HTTP opaque tag value.
     */
    public String getName() {
        return this.name;
    }

    /** {@inheritDoc} */
    @Override
    public int hashCode() {
        return format().hashCode();
    }

    /**
     * Indicates if the tag is weak.
     *
     * @return True if the tag is weak, false if the tag is strong.
     */
    public boolean isWeak() {
        return this.weak;
    }

    /**
     * Returns the name.
     *
     * @return The name.
     */
    @Override
    public String toString() {
        return getName();
    }
}
