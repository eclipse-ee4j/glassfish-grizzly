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

import org.glassfish.grizzly.Buffer;
import org.glassfish.grizzly.Connection;
import org.glassfish.grizzly.filterchain.BaseFilter;
import org.glassfish.grizzly.http.util.DataChunk;
import org.glassfish.grizzly.http.util.Header;
import org.glassfish.grizzly.memory.Buffers;
import org.glassfish.grizzly.memory.MemoryManager;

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

    /**
     * Selects, out of the given library, the {@link ContentEncoding}s to decode the incoming content of the
     * {@link HttpHeader} with, according to its Content-Encoding header. The selected encodings are available through
     * {@link HttpHeader#getContentEncodings()}.
     *
     * @param httpHeader the incoming {@link HttpHeader}
     * @param encodingsLibrary the {@link ContentEncoding}s which may be applied, or <code>null</code> if there are none
     * @param removeHandledHeaders whether the content codings the selected encodings decode are removed from the
     * Content-Encoding header
     * @since 5.0.5
     */
    protected static void setContentEncodingsOnParsing(final HttpHeader httpHeader, final ContentEncoding[] encodingsLibrary,
            final boolean removeHandledHeaders) {
        if (httpHeader.isIgnoreContentModifiers()) {
            // ignore the content encoding
            return;
        }

        final DataChunk bc = httpHeader.getHeaders().getValue(Header.ContentEncoding);

        if (bc != null) {
            final List<ContentEncoding> encodings = httpHeader.getContentEncodings(true);
            int currentIdx = 0;

            int commaIdx;
            int endMatchDecoded = -1;
            do {
                commaIdx = bc.indexOf(',', currentIdx);
                int endMatch = commaIdx >= 0 ? commaIdx : bc.getLength();
                final ContentEncoding ce = lookupContentEncoding(encodingsLibrary, bc, currentIdx);
                if (ce != null && ce.wantDecode(httpHeader)) {
                    endMatchDecoded = endMatch;
                    encodings.add(0, ce);
                } else {
                    // if encoding was not found or doesn't want to decode -
                    // following could not be applied
                    break;
                }
                currentIdx = commaIdx + 1;
            } while (commaIdx >= 0);

            if (removeHandledHeaders) {
                if (endMatchDecoded < bc.getLength()) {
                    endMatchDecoded += 1;
                }
                if (bc.getType() == DataChunk.Type.String) {
                    // the start of a String value, as the HTTP/2 header values are, can't be moved
                    final String value = bc.toString();
                    int start = endMatchDecoded;
                    while (start < value.length() && Character.isWhitespace(value.charAt(start))) {
                        start++;
                    }
                    bc.setString(value.substring(start));
                } else {
                    bc.setStart(bc.getStart() + endMatchDecoded);
                    if (bc.getLength() != 0) {
                        bc.trimLeft();
                    }
                }
                if (bc.getLength() == 0) {
                    httpHeader.getHeaders().removeHeader(Header.ContentEncoding);
                }
            }
        }
    }

    /**
     * Applies the {@link ContentEncoding}s selected for the incoming {@link HttpHeader} to the {@link HttpContent}.
     *
     * @param probesSource the {@link HttpCodecFilter} whose {@link HttpProbe}s are notified about the decoding, or
     * <code>null</code> if none
     * @param connection the {@link Connection} the content is read from
     * @param httpContent the incoming {@link HttpContent}, which is recycled if an encoding consumes the content without
     * producing any output yet
     * @param parsingState the state, which keeps the input an encoding has left undecoded until the next content
     * @return the decoded {@link HttpContent}, which may be the given one, or <code>null</code> if an encoding hasn't
     * produced any output yet
     * @since 5.0.5
     */
    protected static HttpContent decodeContent(final HttpCodecFilter probesSource, final Connection connection, final HttpContent httpContent,
            final HttpCodecFilter.ContentParsingState parsingState) {
        final MemoryManager memoryManager = connection.getMemoryManager();
        final HttpHeader httpHeader = httpContent.getHttpHeader();
        final List<ContentEncoding> encodings = httpHeader.getContentEncodings(true);

        HttpContent content = httpContent;
        final int encodingsNum = encodings.size();
        for (int i = 0; i < encodingsNum; i++) {
            final ContentEncoding encoding = encodings.get(i);

            if (probesSource != null) {
                HttpProbeNotifier.notifyContentEncodingParse(probesSource, connection, httpHeader, content.getContent(), encoding);
            }

            // Check if there is a remainder buffer left from the last decoding
            final Buffer oldRemainder = parsingState.removeContentDecodingRemainder(i);
            if (oldRemainder != null) {
                // If yes - append the remainder and the new buffer
                final Buffer newChunk = content.getContent();
                content.setContent(Buffers.appendBuffers(memoryManager, oldRemainder, newChunk));
            }

            // Decode
            final ParsingResult result = encoding.decode(connection, content);

            // Check if there is remainder left after decoding
            final Buffer newRemainder = result.getRemainderBuffer();
            if (newRemainder != null) {
                // If yes - save it
                parsingState.setContentDecodingRemainder(i, newRemainder);
            }

            final HttpContent decodedContent = result.getHttpContent();

            result.recycle();

            if (decodedContent == null) {
                content.recycle();
                return null;
            }

            if (probesSource != null) {
                HttpProbeNotifier.notifyContentEncodingParseResult(probesSource, connection, httpHeader, decodedContent.getContent(), encoding);
            }

            content = decodedContent;
        }

        return content;
    }

    private static ContentEncoding lookupContentEncoding(final ContentEncoding[] encodingsLibrary, final DataChunk bc, final int startIdx) {
        if (encodingsLibrary == null) {
            return null;
        }
        for (final ContentEncoding encoding : encodingsLibrary) {
            if (lookupAlias(encoding, bc, startIdx)) {
                return encoding;
            }
        }
        return null;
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
