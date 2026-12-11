/*
 * Copyright (c) 2026 Contributors to the Eclipse Foundation. All rights reserved.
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
package org.glassfish.grizzly.http.server;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.glassfish.grizzly.http.HttpRequestPacket;
import org.glassfish.grizzly.http.Protocol;
import org.junit.Test;

/**
 * {@link Response#isHttp2(HttpRequestPacket)} decides whether the zero-copy sendfile is possible, so it must not fail on
 * a protocol it can't parse, which an AJP proxy may forward as is.
 */
public class ResponseHttp2DetectionTest {

    @Test
    public void http2IsDetected() {
        assertTrue(Response.isHttp2(request(Protocol.HTTP_2_0)));
    }

    @Test
    public void http1IsNotHttp2() {
        assertFalse(Response.isHttp2(request(Protocol.HTTP_1_1)));
        assertFalse(Response.isHttp2(request(Protocol.HTTP_1_0)));
    }

    @Test
    public void unparseableProtocolIsNotHttp2() {
        final HttpRequestPacket request = HttpRequestPacket.builder().method("GET").uri("/").build();
        request.getProtocolDC().setString("HTTP/3");

        assertFalse(Response.isHttp2(request));
    }

    private static HttpRequestPacket request(final Protocol protocol) {
        final HttpRequestPacket request = HttpRequestPacket.builder().method("GET").uri("/").build();
        request.setProtocol(protocol);
        return request;
    }
}
