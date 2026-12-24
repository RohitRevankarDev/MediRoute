import Link from "next/link";
import { Activity, Ambulance, ArrowRight, Check, Clock3, HeartPulse, MapPin, ShieldCheck } from "lucide-react";
import { APP_NAME, DESCRIPTION, TAGLINE } from "@/lib/brand";

const PHASE_ONE = ["Medical Dispatch (P1/P2)", "Auto-GPS pickup", "20 m arrival geofence", "After-care summary"];
const PLANNED = ["ER pre-alert & hospital handover", "Silent Safety SOS", "Medicines (P4)", "Doctor appointments"];

export default function LandingPage() {
  return (
    <main className="landing-page">
      <header className="landing-nav">
        <Link className="brand-lockup" href="/" aria-label={`${APP_NAME} home`}>
          <span className="brand-mark"><Ambulance size={20} /></span>
          <span><strong>{APP_NAME}</strong><small>{TAGLINE}</small></span>
        </Link>
        <nav aria-label="Main navigation">
          <a href="#how-it-works">How It Works</a>
          <Link href="/login">Patient Portal</Link>
          <Link href="/hospital/login">Hospital Desk</Link>
          <Link className="landing-nav-cta" href="/emergency">Open Emergency Map <ArrowRight size={15} /></Link>
        </nav>
      </header>

      <section className="landing-hero">
        <div className="landing-hero-copy">
          <span className="landing-eyebrow"><Activity size={14} /> REAL-TIME EMERGENCY COORDINATION</span>
          <h1>Every second routed.<br /><em>Live GPS emergency dispatch.</em></h1>
          <p>Guest SOS, auto-GPS pickup, a 20 m arrival geofence with zero OTP delay, and a clear after-care summary—tracked in one place.</p>
          <div className="landing-hero-actions">
            <Link className="landing-button landing-button-emergency" href="/emergency"><HeartPulse size={17} /> Emergency SOS (No Login Needed)</Link>
            <Link className="landing-button landing-button-primary" href="/login">Sign In / Create Account <ArrowRight size={16} /></Link>
            <Link className="landing-button landing-button-outline" href="/hospital/login">Hospital Desk Login</Link>
          </div>
          <small className="landing-safety-note"><ShieldCheck size={14} /> Emergency access stays available without an account.</small>
        </div>

        <div className="landing-preview" aria-label="Dispatch timeline preview">
          <div className="landing-preview-header"><span>MEDICAL RESPONSE</span><span className="landing-live-pill"><i /> LIVE FLOW</span></div>
          <h3>One coordinated journey</h3>
          <p>From first alert to patient arrival.</p>
          <ol className="landing-timeline">
            {[
              ["Requested", "Alert received"],
              ["Accepted & dispatched", "Crew moving to patient"],
              ["20 m Arrival", "Geofence confirms arrival"],
              ["After-care", "Completion and demo receipt"],
            ].map(([label, description], index) => (
              <li key={label} className={index === 1 ? "is-current" : ""}>
                <span className="landing-timeline-node">{index === 0 ? <Check size={13} /> : index === 1 ? <Ambulance size={13} /> : index === 2 ? <MapPin size={13} /> : <Clock3 size={13} />}</span>
                <span><strong>{label}</strong><small>{description}</small></span>
                {index === 1 && <span className="landing-timeline-state">IN PROGRESS</span>}
              </li>
            ))}
          </ol>
          <div className="landing-preview-foot"><span>HUBBALLI · DEMO CITY</span><span>Dispatch simulation</span></div>
        </div>
      </section>

      <section id="how-it-works" className="landing-value-section">
        <div className="landing-section-heading"><span>BUILT AROUND THE RESPONSE</span><h2>Clear coordination, from request to arrival.</h2></div>
        <div className="landing-value-grid">
          <article><span><Clock3 size={18} /></span><h3>No OTP delay</h3><p>Guest SOS stays available immediately. Arrival is confirmed by GPS geofencing, not a code.</p></article>
          <article><span><MapPin size={18} /></span><h3>Nearby hospital selection</h3><p>Find real nearby hospitals around the patient's selected location and share the selected destination across portals.</p></article>
          <article><span><ShieldCheck size={18} /></span><h3>Full SLA audit trail</h3><p>Persisted timestamps keep each response milestone visible across the patient and staff portals.</p></article>
        </div>
      </section>

      <section className="landing-roadmap">
        <article><span className="roadmap-live-dot" /> <div><strong>Live in Phase 1</strong><p>{PHASE_ONE.join(" · ")}</p></div></article>
        <article><span className="roadmap-planned-dot" /> <div><strong>Planned next</strong><p>{PLANNED.join(" · ")}</p></div></article>
      </section>

      <footer className="landing-footer">
        <span><strong>{APP_NAME}</strong> · {DESCRIPTION}</span>
        <span>Current demo covers dispatch through patient arrival; ER transfer and restocking are not implemented. No external emergency contacts are called.</span>
      </footer>
    </main>
  );
}
