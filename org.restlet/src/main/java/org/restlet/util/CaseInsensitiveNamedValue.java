/**
 * Copyright 2005-2026 Qlik
 *<p>
 * The content of this file is subject to the terms of the Apache 2.0 open
 * source license available at https://www.opensource.org/licenses/apache-2.0
 *<p>
 * Restlet is a registered trademark of QlikTech International AB.
 */
package org.restlet.util;

/**
 * A named value whose name ignores the case, such as an HTTP header name. A {@link Series} of such
 * entries compares the names ignoring the case when a lookup does not say otherwise.
 *
 * @see Series
 * @see org.restlet.data.Header
 */
public interface CaseInsensitiveNamedValue extends NamedValue<String> {}
