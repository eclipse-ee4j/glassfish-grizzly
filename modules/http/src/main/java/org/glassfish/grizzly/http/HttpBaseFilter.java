/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation.
 * Copyright (c) 2012, 2020 Oracle and/or its affiliates. All rights reserved.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License v. 2.0, which is available at
 * http://www.eclipse.org/legal/epl-2.0.
 *
 * This Source Code may also be made available under the following Secondary
 * Licenses when the conditions for such availability set forth in the
 * Eclipse Public License v. 2.0 are satisfied: GNU General Public License,
 * version 2 with the GNU Classpath Exception, which is available at
 * https://www.gnu.org/software/classpath/license.html.
 *
 * SPDX-License-Identifier: EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0
 */

package org.glassfish.grizzly.http;

import java.util.List;

import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.http.util.DataChunk;
import org.glassfish.grizzly.http.util.Header;

/**
 * Base HTTP Filter. Might be extended by Filters, which implement HTTP-based protocols to get finer access to
 * {@link HttpRequestPacket}, {@link HttpResponsePacket} objects.
 *
 * @author Alexey Stashok
 */
public class HttpBaseFilter extends BaseFilter {

    /**
     * Binds {@link HttpRequestPacket} and {@link HttpResponsePacket} objects.
     *
     * @param request
     * @param response
     *
     * @see {@link HttpRequestPacket#setResponse(org.glassfish.grizzly.http.HttpResponsePacket)}
     * @see {@link HttpResponsePacket#setRequest(org.glassfish.grizzly.http.HttpRequestPacket)}
     */
    protected void bind(final HttpRequestPacket request, final HttpResponsePacket response) {
        request.setResponse(response);
        response.setRequest(request);
    }

    /**
     * Selects, out of the given library, the {@link ContentEncoding}s to apply to the outgoing content of the
     * {@link HttpHeader}, unless they have been selected already. The selected encodings are available through
     * {@link HttpHeader#getContentEncodings()}; serializing them into the Content-Encoding header is left to the caller.
     *
     * @param httpHeader the outgoing {@link HttpHeader}
     * @param encodingsLibrary the {@link ContentEncoding}s which may be applied, or <code>null</code> if there are none
     * @return <code>true</code> if this call has made the selection, or <code>false</code> if the content encodings had
     * been selected before or are ignored for the {@link HttpHeader}
     * @since 5.0.4
     */
    protected static boolean setContentEncodingsOnSerializing(final HttpHeader httpHeader, final ContentEncoding[] encodingsLibrary) {
        if (httpHeader.isIgnoreContentModifiers()) {
            // ignore the content encoding
            return false;
        }

        // If content encoders have been already set - skip lookup phase
        if (httpHeader.isContentEncodingsSelected()) {
            return false;
        }

        httpHeader.setContentEncodingsSelected(true);

        if (encodingsLibrary == null) {
            return true;
        }

        final DataChunk bc = httpHeader.getHeaders().getValue(Header.ContentEncoding);

        final boolean isSomeEncodingApplied = bc != null && bc.getLength() > 0;
        if (isSomeEncodingApplied && bc.equals("identity")) {
            // remove the header as it's illegal to include the content-encoding
            // header with a value of identity. Since the value is identity,
            // return without applying any transformation.
            httpHeader.getHeaders().removeHeader(Header.ContentEncoding);
            return true;
        }

        final List<ContentEncoding> httpPacketEncoders = httpHeader.getContentEncodings(true);

        for (final ContentEncoding encoding : encodingsLibrary) {
            if (isSomeEncodingApplied) {
                // If the current encoding is already applied - don't add it to httpPacketEncoders
                if (lookupAlias(encoding, bc, 0)) {
                    continue;
                }
            }

            if (encoding.wantEncode(httpHeader)) {
                httpPacketEncoders.add(encoding);
            }
        }

        return true;
    }

    /**
     * Applies the {@link ContentEncoding}s selected for the outgoing {@link HttpHeader} to the {@link HttpContent}.
     *
     * @param probesSource the {@link HttpCodecFilter} whose {@link HttpProbe}s are notified about the encoding, or
     * <code>null</code> if none
     * @param connection the {@link Connection} the content is written to
     * @param httpContent the outgoing {@link HttpContent}
     * @param recycleOriginal whether the given {@link HttpContent} may be recycled, if an encoding consumes the content
     * without producing any output yet; the {@link HttpContent}s the encodings return in place of it are recycled then
     * anyway
     * @return the encoded {@link HttpContent}, which may be the given one, or <code>null</code> if an encoding hasn't
     * produced any output yet
     * @since 5.0.4
     */
    protected static HttpContent encodeContent(final HttpCodecFilter probesSource, final Connection connection, final HttpContent httpContent,
            final boolean recycleOriginal) {
        final HttpHeader httpHeader = httpContent.getHttpHeader();
        final List<ContentEncoding> encodings = httpHeader.getContentEncodings(true);

        HttpContent content = httpContent;
        for (final ContentEncoding encoding : encodings) {
            // Encode
            if (probesSource != null) {
                HttpProbeNotifier.notifyContentEncodingSerialize(probesSource, connection, httpHeader,
                                                                 content.getContent(), encoding);
            }

            final HttpContent encodedContent = encoding.encode(connection, content);

            if (encodedContent == null) {
                if (recycleOriginal || content != httpContent) {
                    content.recycle();
                }
                return null;
            }

            if (probesSource != null) {
                HttpProbeNotifier.notifyContentEncodingSerializeResult(probesSource, connection, httpHeader,
                                                                       encodedContent.getContent(), encoding);
            }

            content = encodedContent;
        }

        return content;
    }

    static boolean lookupAlias(final ContentEncoding encoding, final DataChunk aliasBuffer, final int startIdx) {
        final String[] aliases = encoding.getAliases();

        for (final String alias : aliases) {
            final int aliasLen = alias.length();

            for (int i = 0; i < aliasLen; i++) {
                if (aliasBuffer.startsWithIgnoreCase(alias, startIdx)) {
                    return true;
                }
            }
        }

        return false;
    }
}
