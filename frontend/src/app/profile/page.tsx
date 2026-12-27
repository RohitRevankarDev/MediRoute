"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useState, type FormEvent } from "react";
import { ArrowLeft, Check, Clock3, LogOut, ShieldCheck } from "lucide-react";
import RoleGuard from "@/components/RoleGuard";
import { api } from "@/lib/api";
import { formatDispatchStatus } from "@/lib/dispatchStatus";
import type { TrackPayload, UserProfile } from "@/lib/types";

const PATIENT_ROLES: UserProfile["role"][] = ["PATIENT"];
const BLOOD_GROUPS = ["O_NEG", "O_POS", "A_NEG", "A_POS", "B_NEG", "B_POS", "AB_NEG", "AB_POS"];

function responseTime(request: TrackPayload): string {
  if (!request.acceptedAt || !request.arrivedAt) return "—";
  const seconds = Math.max(0, Math.round((Date.parse(request.arrivedAt) - Date.parse(request.acceptedAt)) / 1000));
  return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
}

function totalResponseTime(request: TrackPayload): string {
  const completedAt = request.arrivedAt ?? request.completedAt;
  const startedAt = request.requestedAt ?? request.createdAt;
  if (!completedAt || !startedAt) return "—";
  const seconds = Math.max(0, Math.round((Date.parse(completedAt) - Date.parse(startedAt)) / 1000));
  return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
}

function localDate(value: string | null): string {
  return value ? new Date(value).toLocaleString("en-IN", { dateStyle: "medium", timeStyle: "short" }) : "—";
}

function PatientProfileContent() {
  const router = useRouter();
  const [profile, setProfile] = useState<UserProfile | null>(null);
  const [history, setHistory] = useState<TrackPayload[]>([]);
  const [busy, setBusy] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState("");
  const [message, setMessage] = useState("");

  useEffect(() => {
    let active = true;
    void Promise.all([api.auth.me(), api.myHistory()])
      .then(([user, rides]) => {
        if (!active) return;
        setProfile(user);
        setHistory(rides);
      })
      .catch((cause: unknown) => {
        if (active) setError(cause instanceof Error ? cause.message : "Profile data could not be loaded.");
      })
      .finally(() => { if (active) setBusy(false); });
    return () => { active = false; };
  }, []);

  const saveProfile = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (!profile || saving) return;
    setSaving(true);
    setError("");
    setMessage("");
    try {
      setProfile(await api.auth.updateProfile({
        fullName: profile.fullName,
        phone: profile.phone ?? "",
        bloodGroup: profile.bloodGroup ?? "",
        emergencyContactName: profile.emergencyContactName ?? "",
        emergencyContactPhone: profile.emergencyContactPhone ?? "",
        allergiesNote: profile.allergiesNote ?? "",
      }));
      setMessage("Medical profile saved.");
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "Profile changes could not be saved.");
    } finally {
      setSaving(false);
    }
  };

  const update = (field: keyof UserProfile, value: string) => {
    setProfile((current) => current ? { ...current, [field]: value } : current);
  };

  return (
    <main className="profile-page">
      <header className="profile-topbar">
        <Link href="/emergency"><ArrowLeft size={15} /> Back to Emergency Map</Link>
        <div className="profile-topbar-actions">
          <span><ShieldCheck size={15} /> PATIENT PROFILE</span>
          <button type="button" className="profile-signout" onClick={() => {
            api.auth.signOut();
            router.replace("/login");
          }}><LogOut size={14} /> Sign Out</button>
        </div>
      </header>
      <div className="profile-content">
        <section className="profile-card">
          <span className="eyebrow">MEDICAL PROFILE · PROTOTYPE STORAGE</span>
          <h1>Medical profile &amp; history</h1>
          <p>Optional information can help the response team. It never delays an emergency request.</p>
          {busy ? <p role="status">Loading your profile…</p> : profile && (
            <form className="profile-form" onSubmit={(event) => void saveProfile(event)}>
              <label>Full name
                <input required maxLength={160} value={profile.fullName} onChange={(event) => update("fullName", event.target.value)} />
              </label>
              <label>Email
                <input value={profile.email} readOnly />
              </label>
              <label>Phone (optional)
                <input type="tel" maxLength={40} value={profile.phone ?? ""} onChange={(event) => update("phone", event.target.value)} />
              </label>
              <label>Blood group (optional)
                <select value={profile.bloodGroup ?? ""} onChange={(event) => update("bloodGroup", event.target.value)}>
                  <option value="">Not provided</option>
                  {BLOOD_GROUPS.map((group) => <option key={group} value={group}>{group.replace("_", " ")}</option>)}
                </select>
              </label>
              <label>Allergies / conditions (optional)
                <textarea maxLength={1000} value={profile.allergiesNote ?? ""} onChange={(event) => update("allergiesNote", event.target.value)} />
              </label>
              <div className="profile-form-row">
                <label>Emergency contact name
                  <input maxLength={160} value={profile.emergencyContactName ?? ""} onChange={(event) => update("emergencyContactName", event.target.value)} />
                </label>
                <label>Emergency contact phone
                  <input type="tel" maxLength={40} value={profile.emergencyContactPhone ?? ""} onChange={(event) => update("emergencyContactPhone", event.target.value)} />
                </label>
              </div>
              {error && <p className="auth-error" role="alert">{error}</p>}
              {message && <p className="profile-saved" role="status"><Check size={15} /> {message}</p>}
              <button className="auth-submit" type="submit" disabled={saving}>{saving ? "Saving…" : "Save profile"}</button>
            </form>
          )}
        </section>

        <section className="profile-history" id="past-trips">
          <div className="profile-history-heading"><div><span className="eyebrow">YOUR RECORD</span><h2>Past Trips</h2></div><span><Clock3 size={14} /> {history.length} trips</span></div>
          {history.length === 0 ? <p className="profile-empty">{busy ? "Loading request history…" : "Your past dispatches will appear here."}</p> : (
            <div className="profile-history-list">
              {history.map((request) => (
                <article className="profile-history-item" key={request.requestId}>
                  <div><strong>{request.hospitalName ?? "Hospital coordination"}</strong><small>Request #{request.requestId} · {localDate(request.requestedAt ?? request.createdAt)}</small></div>
                  <span className={`profile-status-badge profile-status-${(request.workflowStatus ?? request.status).toLowerCase()}`}>
                    {formatDispatchStatus(request.workflowStatus ?? request.status)}
                  </span>
                  <span>Response · {responseTime(request)}<small>Total SLA · {totalResponseTime(request)}</small></span>
                  <span className={request.paymentStatus && request.paymentStatus !== "PENDING" ? "profile-payment-badge" : "profile-payment-pending"}>
                    {request.paymentStatus ? request.paymentStatus.replace(/_/g, " ") : "Demo billing pending"}
                  </span>
                  <Link className="profile-track-link" href={`/track/${request.requestId}`}>View tracking</Link>
                </article>
              ))}
            </div>
          )}
        </section>
      </div>
    </main>
  );
}

export default function PatientProfilePage() {
  return <RoleGuard roles={PATIENT_ROLES} loginPath="/login"><PatientProfileContent /></RoleGuard>;
}
