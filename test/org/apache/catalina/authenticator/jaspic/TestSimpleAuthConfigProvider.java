/**
 *  Licensed to the Apache Software Foundation (ASF) under one or more
 *  contributor license agreements.  See the NOTICE file distributed with
 *  this work for additional information regarding copyright ownership.
 *  The ASF licenses this file to You under the Apache License, Version 2.0
 *  (the "License"); you may not use this file except in compliance with
 *  the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.apache.catalina.authenticator.jaspic;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.security.auth.Subject;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.CallbackHandler;
import javax.security.auth.callback.UnsupportedCallbackException;

import jakarta.security.auth.message.AuthException;
import jakarta.security.auth.message.AuthStatus;
import jakarta.security.auth.message.MessageInfo;
import jakarta.security.auth.message.MessagePolicy;
import jakarta.security.auth.message.callback.PasswordValidationCallback;
import jakarta.security.auth.message.config.AuthConfigFactory;
import jakarta.security.auth.message.config.AuthConfigProvider;
import jakarta.security.auth.message.config.ServerAuthConfig;
import jakarta.security.auth.message.module.ServerAuthModule;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import org.apache.catalina.Context;
import org.apache.catalina.startup.TesterMapRealm;
import org.apache.catalina.startup.TesterServlet;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.tomcat.util.buf.ByteChunk;

/**
 * Tests that a single {@link SimpleAuthConfigProvider}, shared by multiple web applications, does not cause one web
 * application to authenticate users using the configuration (and hence the Realm) of another web application.
 */
public class TestSimpleAuthConfigProvider extends TomcatBaseTest {

    private static final String SERVER_AUTH_MODULE_KEY_PREFIX =
            "org.apache.catalina.authenticator.jaspic.ServerAuthModule.";

    private static final String CONTEXT_PATH_A = "/a";
    private static final String CONTEXT_PATH_B = "/b";

    private static final String USER_A = "userA";
    private static final String PWD_A = "pwdA";
    private static final String USER_B = "userB";
    private static final String PWD_B = "pwdB";
    private static final String ROLE = "role";

    private AuthConfigProvider provider;


    @After
    public void removeProviderRegistration() {
        if (provider != null) {
            AuthConfigFactory factory = AuthConfigFactory.getFactory();
            for (String registrationID : factory.getRegistrationIDs(provider)) {
                factory.removeRegistration(registrationID);
            }
            provider = null;
        }
    }


    @Test
    public void testServerAuthConfigNotSharedBetweenAppContexts() throws Exception {
        // Not registered with the AuthConfigFactory
        SimpleAuthConfigProvider simpleProvider = new SimpleAuthConfigProvider(createConfigProperties(), null);

        CallbackHandler handlerA = callbacks -> {
            // NO-OP
        };
        CallbackHandler handlerB = callbacks -> {
            // NO-OP
        };

        ServerAuthConfig serverAuthConfigA =
                simpleProvider.getServerAuthConfig("HttpServlet", "localhost /a", handlerA);
        ServerAuthConfig serverAuthConfigB =
                simpleProvider.getServerAuthConfig("HttpServlet", "localhost /b", handlerB);

        Assert.assertNotSame(serverAuthConfigA, serverAuthConfigB);
        Assert.assertEquals("localhost /a", serverAuthConfigA.getAppContext());
        Assert.assertEquals("localhost /b", serverAuthConfigB.getAppContext());
    }


    @Test
    public void testCredentialsNotValidAcrossContexts() throws Exception {
        Tomcat tomcat = getTomcatInstance();

        addContext(tomcat, CONTEXT_PATH_A, USER_A, PWD_A);
        addContext(tomcat, CONTEXT_PATH_B, USER_B, PWD_B);

        // A single default provider, shared by every web application
        provider = new SimpleAuthConfigProvider(createConfigProperties(), AuthConfigFactory.getFactory());

        tomcat.start();

        // Valid credentials for /a. This is the first use of the shared provider.
        Assert.assertEquals(HttpServletResponse.SC_OK, doRequest(CONTEXT_PATH_A, USER_A, PWD_A));

        // Credentials for /a must not be accepted by /b
        Assert.assertEquals(HttpServletResponse.SC_UNAUTHORIZED, doRequest(CONTEXT_PATH_B, USER_A, PWD_A));

        // Valid credentials for /b
        Assert.assertEquals(HttpServletResponse.SC_OK, doRequest(CONTEXT_PATH_B, USER_B, PWD_B));

        // Credentials for /b must not be accepted by /a
        Assert.assertEquals(HttpServletResponse.SC_UNAUTHORIZED, doRequest(CONTEXT_PATH_A, USER_B, PWD_B));

        // No credentials
        Assert.assertEquals(HttpServletResponse.SC_UNAUTHORIZED, doRequest(CONTEXT_PATH_A, null, null));
        Assert.assertEquals(HttpServletResponse.SC_UNAUTHORIZED, doRequest(CONTEXT_PATH_B, null, null));
    }


    private static Map<String,Object> createConfigProperties() {
        Map<String,Object> properties = new HashMap<>();
        properties.put(SERVER_AUTH_MODULE_KEY_PREFIX + "1", TesterBasicServerAuthModule.class.getName());
        return properties;
    }


    private static void addContext(Tomcat tomcat, String contextPath, String user, String pwd) {
        Context ctx = tomcat.addContext(contextPath, null);

        Tomcat.addServlet(ctx, "TesterServlet", new TesterServlet());
        ctx.addServletMappingDecoded("/", "TesterServlet");

        // Each web application has its own Realm with its own users
        TesterMapRealm realm = new TesterMapRealm();
        realm.addUser(user, pwd);
        realm.addUserRole(user, ROLE);
        ctx.setRealm(realm);
    }


    private int doRequest(String contextPath, String user, String pwd) throws Exception {
        Map<String,List<String>> reqHeaders = new HashMap<>();
        if (user != null) {
            String credentials = user + ":" + pwd;
            String authorization =
                    "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
            List<String> values = new ArrayList<>();
            values.add(authorization);
            reqHeaders.put("Authorization", values);
        }
        ByteChunk bc = new ByteChunk();
        return getUrl("http://localhost:" + getPort() + contextPath + "/", bc, reqHeaders, null);
    }


    /**
     * Minimal BASIC style module that validates the provided credentials using the {@link CallbackHandler} it was
     * initialised with.
     */
    public static class TesterBasicServerAuthModule implements ServerAuthModule {

        private volatile CallbackHandler handler;

        @Override
        public void initialize(MessagePolicy requestPolicy, MessagePolicy responsePolicy, CallbackHandler handler,
                @SuppressWarnings("rawtypes") Map options) throws AuthException {
            this.handler = handler;
        }


        @Override
        public Class<?>[] getSupportedMessageTypes() {
            return new Class[] { HttpServletRequest.class, HttpServletResponse.class };
        }


        @Override
        public AuthStatus validateRequest(MessageInfo messageInfo, Subject clientSubject, Subject serviceSubject)
                throws AuthException {
            HttpServletRequest request = (HttpServletRequest) messageInfo.getRequestMessage();
            HttpServletResponse response = (HttpServletResponse) messageInfo.getResponseMessage();

            String authorization = request.getHeader("Authorization");
            if (authorization != null && authorization.startsWith("Basic ")) {
                String decoded = new String(Base64.getDecoder().decode(authorization.substring(6)),
                        StandardCharsets.UTF_8);
                int colon = decoded.indexOf(':');
                if (colon > 0) {
                    PasswordValidationCallback pvc = new PasswordValidationCallback(clientSubject,
                            decoded.substring(0, colon), decoded.substring(colon + 1).toCharArray());
                    try {
                        handler.handle(new Callback[] { pvc });
                    } catch (IOException | UnsupportedCallbackException e) {
                        throw new AuthException(e);
                    }
                    if (pvc.getResult()) {
                        return AuthStatus.SUCCESS;
                    }
                }
            }

            response.setHeader("WWW-Authenticate", "Basic realm=\"test\"");
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return AuthStatus.SEND_FAILURE;
        }


        @Override
        public AuthStatus secureResponse(MessageInfo messageInfo, Subject serviceSubject) throws AuthException {
            return AuthStatus.SEND_SUCCESS;
        }


        @Override
        public void cleanSubject(MessageInfo messageInfo, Subject subject) throws AuthException {
            // NO-OP
        }
    }
}
