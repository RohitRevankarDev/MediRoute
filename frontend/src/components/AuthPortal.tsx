"use client";

import { useCallback, useEffect, useRef, useState, type FormEvent } from "react";
import Link from "next/link";
import { ArrowLeft, CheckCircle2, ShieldCheck } from "lucide-react";
import { api } from "@/lib/api";
import { APP_NAME } from "@/lib/brand";
import type { AuthResponse, UserRole } from "@/lib/types";

type PortalKind = "patient-login" | "patient-register" | "hospital" | "control-room";

declare global {
  interface Window {
    google?: {
      accounts?: {
        id?: {
          initialize: (options: {
            client_id: string;
            callback: (response: { credential: string }) => void;
          }) => void;
          renderButton: (element: HTMLElement, options: Record<string, string>) => void;
        };
      };
    };
  }
}

const GOOGLE_CLIENT_ID = process.env.NEXT_PUBLIC_GOOGLE_CLIENT_ID ?? "";
const DEMO_MODE = process.env.NEXT_PUBLIC_DEMO_MODE === "true";

function destinationFor(role: UserRole): string {
  if (role === "HOSPITAL_DESK") return "/hospital";
  if (role === "CONTROL_ROOM") return "/control-room";
  return "/emergency";
}

export default function AuthPortal({ kind }: { kind: PortalKind }) {
  const isRegister = kind === "patient-register";
  const isPatient = kind === "patient-login" || isRegister;
  const requiredStaffRole: UserRole | null = kind === "hospital"
    ? "HOSPITAL_DESK"
    : kind === "control-room" ? "CONTROL_ROOM" : null;
  const title = isRegister
    ? "Create your patient account"
    : requiredStaffRole === "HOSPITAL_DESK"
      ? "Hospital Desk sign in"
      : requiredStaffRole === "CONTROL_ROOM"
        ? "Control Room sign in"
        : "Welcome back";
  const [fullName, setFullName] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [phone, setPhone] = useState("");
  const [passwordVisible, setPasswordVisible] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const googleButtonRef = useRef<HTMLDivElement>(null);

  const finishSignIn = useCallback((response: AuthResponse) => {
    if (requiredStaffRole && response.user.role !== requiredStaffRole) {
      api.auth.signOut();
      setError("This account does not have access to this staff portal.");
      return;
    }
    window.location.assign(destinationFor(response.user.role));
  }, [requiredStaffRole]);

  const signInWithGoogle = useCallback(async (credential: string) => {
    setBusy(true);
    setError("");
    try {
      finishSignIn(await api.auth.google(credential));
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Google Sign-In failed.");
    } finally {
      setBusy(false);
    }
  }, [finishSignIn]);

  useEffect(() => {
    if (!isPatient || !GOOGLE_CLIENT_ID || !googleButtonRef.current) return;
    let active = true;
    const scriptId = "google-identity-services";
    const render = () => {
      const idApi = window.google?.accounts?.id;
      if (!active || !idApi || !googleButtonRef.current) return;
      idApi.initialize({
        client_id: GOOGLE_CLIENT_ID,
        callback: (response) => { void signInWithGoogle(response.credential); },
      });
      idApi.renderButton(googleButtonRef.current, { theme: "outline", size: "large", width: "340" });
    };
    const existing = document.getElementById(scriptId) as HTMLScriptElement | null;
    if (existing) {
      if (window.google?.accounts?.id) render();
      else existing.addEventListener("load", render, { once: true });
    } else {
      const script = document.createElement("script");
      script.id = scriptId;
      script.src = "https://accounts.google.com/gsi/client";
      script.async = true;
      script.defer = true;
      script.addEventListener("load", render, { once: true });
      script.addEventListener("error", () => {
        if (active) setNotice("Google Sign-In could not load. Email sign-in is still available.");
      }, { once: true });
      document.head.appendChild(script);
    }
    return () => { active = false; };
  }, [isPatient, signInWithGoogle]);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    setBusy(true);
    setError("");
    setNotice("");
    try {
      const response = isRegister
        ? await api.auth.register({ fullName, email, password, ...(phone.trim() ? { phone: phone.trim() } : {}) })
        : await api.auth.login({ email, password });
      finishSignIn(response);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : "Sign-in failed.");
    } finally {
      setBusy(false);
    }
  };

  const demoEmail = requiredStaffRole === "HOSPITAL_DESK"
    ? process.env.NEXT_PUBLIC_DEMO_HOSPITAL_EMAIL ?? ""
    : process.env.NEXT_PUBLIC_DEMO_CONTROL_EMAIL ?? "";
  const demoPassword = requiredStaffRole === "HOSPITAL_DESK"
    ? process.env.NEXT_PUBLIC_DEMO_HOSPITAL_PASSWORD ?? ""
    : process.env.NEXT_PUBLIC_DEMO_CONTROL_PASSWORD ?? "";

  return (
    <main className="auth-page">
      <div className="auth-page-top">
        <Link className="auth-back-link" href="/"><ArrowLeft size={15} /> Back to {APP_NAME}</Link>
        <span className="auth-demo-mark">{DEMO_MODE ? "DEMO SANDBOX" : "SECURE ACCESS"}</span>
      </div>
      <section className="auth-card">
        <div className="auth-card-icon">{requiredStaffRole ? <ShieldCheck size={22} /> : <CheckCircle2 size={22} />}</div>
        {requiredStaffRole && <span className="auth-staff-badge">Authorized {requiredStaffRole === "HOSPITAL_DESK" ? "Hospital Staff" : "Control Room"} Only</span>}
        <h1>{title}</h1>
        <p className="auth-card-subtitle">
          {requiredStaffRole
            ? "Use your assigned staff account to access dispatch operations."
            : "Sign in to keep your medical profile, emergency history and receipts together."}
        </p>

        {isPatient && (
          <div className="auth-google-area">
            {GOOGLE_CLIENT_ID
              ? <div ref={googleButtonRef} className="google-signin-button" />
              : <p className="google-unavailable" role="status">
                Google Sign-In unavailable in local demo — sign in with email &amp; password.
              </p>}
          </div>
        )}

        <form className="auth-form" onSubmit={(event) => void submit(event)}>
          {isRegister && (
            <label>Full name
              <input autoComplete="name" required maxLength={160} value={fullName}
                onChange={(event) => setFullName(event.target.value)} />
            </label>
          )}
          <label>Email
            <input type="email" autoComplete="email" required maxLength={320} value={email}
              onChange={(event) => setEmail(event.target.value)} />
          </label>
          {isRegister && (
            <label>Phone <span className="auth-optional">(optional)</span>
              <input type="tel" autoComplete="tel" maxLength={40} value={phone}
                onChange={(event) => setPhone(event.target.value)} />
            </label>
          )}
          <label>Password
            <span className="auth-password-control">
              <input type={passwordVisible ? "text" : "password"} autoComplete={isRegister ? "new-password" : "current-password"}
                minLength={isRegister ? 8 : undefined} maxLength={72} required value={password}
                onChange={(event) => setPassword(event.target.value)} />
              <button type="button" className="auth-password-toggle" aria-label={passwordVisible ? "Hide password" : "Show password"}
                aria-pressed={passwordVisible} onClick={() => setPasswordVisible((visible) => !visible)}>
                {passwordVisible ? "Hide" : "Show"}
              </button>
            </span>
          </label>
          {error && <p className="auth-error" role="alert">{error}</p>}
          {notice && <p className="auth-notice" role="status">{notice}</p>}
          <button type="submit" className="auth-submit" disabled={busy}>
            {busy ? "Please wait…" : isRegister ? "Create patient account" : "Sign in"}
          </button>
        </form>

        {DEMO_MODE && requiredStaffRole && (
          <div className="demo-credentials-card">
            <strong>Try Demo Sandbox</strong>
            <span>{demoEmail || "Set NEXT_PUBLIC_DEMO_*_EMAIL in frontend environment"}</span>
            <small>Demo-only access · no real dispatches or external contacts</small>
            <button type="button" disabled={!demoEmail} onClick={() => {
              setEmail(demoEmail);
              if (demoPassword) setPassword(demoPassword);
              setNotice(demoPassword
                ? "Demo credentials filled from the explicit demo-mode environment variables."
                : "Email filled. Set the matching NEXT_PUBLIC_DEMO_*_PASSWORD to enable password autofill.");
            }}>Fill Demo Credentials</button>
          </div>
        )}

        {isPatient ? (
          <div className="auth-switch">
            {isRegister ? <>Already registered? <Link href="/login">Sign in</Link></> :
              <>New to {APP_NAME}? <Link href="/register">Create an account</Link></>}
          </div>
        ) : (
          <div className="auth-switch">Staff accounts are provisioned by the system administrator.</div>
        )}
        <p className="auth-emergency-bypass">
          In an urgent emergency right now? <Link href="/emergency">Skip login &amp; open Emergency SOS →</Link>
        </p>
      </section>
      <p className="auth-prototype-note">Demo profiles are stored only for the {APP_NAME} prototype.</p>
    </main>
  );
}
