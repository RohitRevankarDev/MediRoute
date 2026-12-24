package com.medroute.auth;

import com.google.api.client.googleapis.auth.oauth2.GoogleIdToken;
import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.medroute.auth.AuthModels.GoogleIdentity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.List;

@Component
public class GoogleIdentityVerifier {
    private final String clientId;
    private final GoogleIdTokenVerifier verifier;

    public GoogleIdentityVerifier(@Value("${security.google-client-id:}") String clientId) {
        this.clientId = clientId.trim();
        this.verifier = this.clientId.isBlank() ? null :
                new GoogleIdTokenVerifier.Builder(new NetHttpTransport(), GsonFactory.getDefaultInstance())
                        .setAudience(List.of(this.clientId))
                        .build();
    }

    public GoogleIdentity verify(String credential) {
        if (verifier == null) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Google Sign-In is not configured for this environment.");
        }
        try {
            GoogleIdToken token = verifier.verify(credential);
            if (token == null) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "The Google credential is invalid or expired.");
            }
            GoogleIdToken.Payload payload = token.getPayload();
            String issuer = payload.getIssuer();
            if (!"accounts.google.com".equals(issuer) && !"https://accounts.google.com".equals(issuer)) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "The Google credential issuer is invalid.");
            }
            if (!Boolean.TRUE.equals(payload.getEmailVerified())) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Google must verify the account email first.");
            }
            String email = payload.getEmail();
            String subject = payload.getSubject();
            String name = (String) payload.get("name");
            if (email == null || subject == null || email.isBlank() || subject.isBlank()) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "The Google credential has no verified identity.");
            }
            return new GoogleIdentity(subject, email, name == null || name.isBlank()
                    ? email.substring(0, email.indexOf('@')) : name);
        } catch (ResponseStatusException exception) {
            throw exception;
        } catch (GeneralSecurityException | IOException exception) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Google Sign-In verification is temporarily unavailable.", exception);
        }
    }
}
