# MedRoute: AWS EC2 API + Vercel frontend

This setup keeps MySQL private, serves the Spring API over HTTPS with Caddy, and deploys the Next.js UI separately. No deployment is performed by this guide.

## 1. Prepare the EC2 host

1. In AWS **Mumbai (`ap-south-1`)**, create an Ubuntu Server 24.04 LTS instance. Choose `t4g.small` (ARM64) or `t3.small` (AMD64); the Docker build uses multi-architecture base images.
2. Check current Free Tier eligibility and pricing for the selected account/instance, create a zero-spend budget and billing alerts, and review the expected storage, data-transfer, and public IPv4 charges before launch.
3. Create a security group with inbound **22 only from your current IP**, and **80/443 from the internet**. Do not open 3306.
4. SSH to the instance and install Docker Engine plus the Docker Compose plugin using Docker's official Ubuntu instructions. Confirm `docker compose version`.
5. Clone/copy this repository to the host. Create `backend/.env.prod` from `backend/.env.prod.example` and fill in every password, `JWT_SECRET`, and the EC2 public-IP `sslip.io` hostname. `JWT_SECRET` must be at least 32 UTF-8 bytes; for example, generate a value with `openssl rand -hex 32`.
6. Set `CORS_ALLOWED_ORIGINS` to the exact eventual Vercel production origin. Leave Google Client ID empty until configured. For production, use distinct strong demo staff passwords; demo accounts are not public patient signups.
   `TOMTOM_API_KEY` is optional and backend-only. Without it, routes use OSRM geometry plus a modeled India traffic profile; configure it only after reviewing TomTom request and tile quotas for your plan. The backend `.env.prod` already passes this value into the API container.
7. Start from the repository's `deploy` directory:

   ```bash
   cd deploy
   docker compose --env-file ../backend/.env.prod -f docker-compose.prod.yml up -d --build
   docker compose --env-file ../backend/.env.prod -f docker-compose.prod.yml ps
   ```

   Caddy obtains HTTPS for `<EC2-public-IP>.sslip.io` and proxies the API/WebSocket traffic to the backend. MySQL is only on an internal Docker network and has no published port. The named MySQL volume preserves request history across container restarts; do not run `docker compose down -v`.

## 2. Deploy the frontend to Vercel

1. Import the repository into Vercel and set the project **Root Directory** to `frontend`.
2. Configure:
   - `NEXT_PUBLIC_API_URL=https://<EC2-public-IP>.sslip.io`
   - `NEXT_PUBLIC_WS_URL=` (leave blank to derive `wss://` from the API URL)
   - `NEXT_PUBLIC_GOOGLE_CLIENT_ID=` (the Google OAuth Web Client ID, if enabled)
   - `NEXT_PUBLIC_DEMO_MODE=true` for a demo build; set it to `false` for a non-demo deployment.
3. Do not configure `NEXT_PUBLIC_DEMO_*_PASSWORD` in a real deployment; any `NEXT_PUBLIC_*` value is embedded in the browser bundle.
4. After Vercel assigns the production URL, update `CORS_ALLOWED_ORIGINS` in `backend/.env.prod` to the exact origin, such as `https://medroute-demo.vercel.app`, then recreate the backend:

   ```bash
   cd deploy
   docker compose --env-file ../backend/.env.prod -f docker-compose.prod.yml up -d --force-recreate backend
   ```

   Add any custom Vercel production domain explicitly as a separate comma-delimited CORS origin. Preview deployments are not implicitly trusted.

## 3. Optional Google Sign-In

1. In Google Cloud Console, create an OAuth **Web application** client ID.
2. Add `http://localhost:3000` and the exact `https://<app>.vercel.app` origin under **Authorized JavaScript origins** (and any production custom domain).
3. Set the same client ID as `GOOGLE_CLIENT_ID` in `backend/.env.prod` and `NEXT_PUBLIC_GOOGLE_CLIENT_ID` in Vercel, then restart/redeploy the backend and frontend.
4. Google identity tokens are verified by the backend. If no client ID is configured, email/password sign-in remains available and Google sign-in reports that setup is unavailable.

## 4. Local development

Copy `backend/.env.example` to `backend/.env` and `frontend/.env.local.example` to `frontend/.env.local`. Keep `NEXT_PUBLIC_DEMO_MODE=true` only for local demo testing. From the repository root, run:

```powershell
.\dev.ps1
```

The launcher keeps the existing local workflow and starts MySQL (if its Windows service is present), Spring Boot, and Next.js in separate windows. Patient emergency requests remain available without an account; contact buttons are prototype-only and do not place calls.
