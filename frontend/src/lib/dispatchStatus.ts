const STATUS_LABELS: Record<string, string> = {
  REQUESTED: "REQUESTED",
  ESCALATED: "FINDING CREW",
  DECLINED: "REASSIGNING",
  ACCEPTED: "ACCEPTED",
  DISPATCHED: "EN ROUTE",
  ARRIVING: "ARRIVING",
  ARRIVED: "AT PICKUP",
  EN_ROUTE_TO_HOSPITAL: "TO HOSPITAL",
  HOSPITAL_ARRIVED: "AT HOSPITAL",
  COMPLETED: "COMPLETED",
  CANCELLED: "CANCELLED",
};

export function formatDispatchStatus(status: string | null | undefined): string {
  if (!status) return "UPDATING";
  return STATUS_LABELS[status] ?? status.replace(/_/g, " ");
}
