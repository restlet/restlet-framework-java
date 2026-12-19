/**
 * Copyright 2005-2024 Qlik
 * 
 * The contents of this file is subject to the terms of the Apache 2.0 open
 * source license available at http://www.opensource.org/licenses/apache-2.0
 * 
 * Restlet is a registered trademark of QlikTech International AB.
 */

package org.restlet.engine.header;

import org.restlet.data.Warning;
import org.restlet.engine.util.DateUtils;

import java.util.List;

/**
 * Warning header writer.
 * 
 * @author Thierry Boileau
 * 
 * @deprecated The "Warning" header is obsoleted by RFC 9111 (section 5.5). It
 *     is still read and written for compatibility, but it is not supposed to be
 *     generated any more: use "Age" and "Cache-Control" instead.
 */
@Deprecated(since = "2.6.2")
public class WarningWriter extends HeaderWriter<Warning> {

	/**
	 * Writes a warning.
	 * 
	 * @param warnings The list of warnings to format.
	 * @return The formatted warning.
	 */
	public static String write(List<Warning> warnings) {
		return new WarningWriter().append(warnings).toString();
	}

	@Override
	public WarningWriter append(Warning warning) {
		String agent = warning.getAgent();
		String text = warning.getText();

		if (warning.getStatus() == null) {
			throw new IllegalArgumentException("Can't write warning. Invalid status code detected");
		}

		if ((agent == null) || (agent.length() == 0)) {
			throw new IllegalArgumentException("Can't write warning. Invalid agent detected");
		}

		if ((text == null) || (text.length() == 0)) {
			throw new IllegalArgumentException("Can't write warning. Invalid text detected");
		}

		append(Integer.toString(warning.getStatus().getCode()));
		append(" ");
		append(agent);
		append(" ");
		appendQuotedString(text);

		if (warning.getDate() != null) {
			appendQuotedString(DateUtils.format(warning.getDate()));
		}

		return this;
	}

}
