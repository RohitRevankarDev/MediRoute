"use client";

import { useEffect, useState, type ReactNode } from "react";
import { useRouter } from "next/navigation";
import { api, getAuthToken } from "@/lib/api";
import type { UserProfile, UserRole } from "@/lib/types";

export default function RoleGuard({
  roles,
  loginPath,
  children,
}: {
  roles: UserRole[];
  loginPath: string;
  children: ReactNode;
}) {
  const router = useRouter();
  const [authorized, setAuthorized] = useState(false);

  useEffect(() => {
    let active = true;
    if (!getAuthToken()) {
      router.replace(loginPath);
      return () => { active = false; };
    }
    void api.auth.me().then((user: UserProfile) => {
      if (!active) return;
      if (!roles.includes(user.role)) {
        router.replace(loginPath);
        return;
      }
      setAuthorized(true);
    }).catch(() => {
      if (active) router.replace(loginPath);
    });
    return () => { active = false; };
  }, [loginPath, roles, router]);

  if (!authorized) {
    return <main className="auth-loading"><span className="auth-spinner" />Checking secure access…</main>;
  }
  return children;
}
