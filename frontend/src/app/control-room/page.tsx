"use client";

import DispatchWorkspace from "@/components/DispatchWorkspace";
import RoleGuard from "@/components/RoleGuard";
import type { UserRole } from "@/lib/types";

const CONTROL_ROLES: UserRole[] = ["CONTROL_ROOM"];

export default function ControlRoomPage() {
  return (
    <RoleGuard roles={CONTROL_ROLES} loginPath="/control-room/login">
      <DispatchWorkspace initialMode="control" />
    </RoleGuard>
  );
}
