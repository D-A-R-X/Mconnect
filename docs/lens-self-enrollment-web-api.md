# Lens self-enrollment and re-enroll: web + backend handover

**Audience:** the MMS web/backend developer (manjusitedevelopment: Convex + web).
**Status:** the Android (Mconnect) and iOS (FoundationChat) apps are implemented against this contract. They stay
hidden or quiet until the routes below exist on the server, so deploying the backend switches the feature on.

## 1. What the business asked for

1. **Only super admins (and a new permission) see other people's face enrollments.** Everyone else sees only their own.
2. **Every staff member enrolls their own face once after installing the app.** The app shows a task card pinned to
   the top of Home that can't be dismissed. Once the face photos are saved, the task is complete and never shows again.
   The rest of the app stays usable while it is open.
3. **Re-enroll is controlled.** A staff member can't redo their photos on their own. Instead:
   - they **request** a re-enroll from the app, or
   - a **manager** (super admin, or anyone given the new IAM permission `lens.reenroll`) **enables** re-enroll for
     them, on mobile or web.
4. **Re-enroll can cover:**
   - one photo (one head angle),
   - several selected photos, or
   - all photos of a person.

   Managers can also **select several staff at once** and enable re-enroll (all photos) for all of them, for quick
   management.
5. When re-enroll is enabled, the staff member gets the pinned Home task again ("Re-enroll your face"). Once they retake
   the enabled photos, the re-enroll closes automatically.

## 2. Who can do what

| Role | See | Enroll | Re-enroll | Manage re-enroll |
|---|---|---|---|---|
| Super admin (`role = super-admin`) | Everyone | Anyone | Anyone | Enable / revoke for anyone, approve or reject requests |
| `lens.reenroll` (NEW IAM permission) | Everyone | Anyone | Anyone | Same as super admin |
| Every other staff member | **Only themselves** | Themselves, **once** (first enrollment) | Themselves, **only** the photos a manager enabled | Can request a re-enroll and cancel their own pending request |

- **New IAM permission:** `lens.reenroll`, shown on web IAM as **Lens → Re-enroll management**.
- **Existing permission `lens.enroll`:** the apps no longer treat it as "see everyone" (the business decision is
  super admin + `lens.reenroll`).
  - The server may keep accepting it for enrolling others during the transition, but **it must not give a list of
    other staff**.
  - Suggestion: grant `lens.reenroll` to the people who hold `lens.enroll` today.
- **"Manager" below** means super admin OR `lens.reenroll`. Check the explicit permission set. Don't use the blanket
  `isAdmin` flag: many roles carry it (the app does the same; see `LensAccess`).

## 3. Rollout switch

`appSettings` key **`lens.selfEnrollRequired`**: `"true"` (default once deployed) or `"false"`.
- When `"false"`, `GET /api/lens/me` returns `selfEnrollRequired: false` and `task: null` for first enrollment, so no
  Home task appears.
- Re-enroll tasks still show, because a manager enabled them on purpose.
- Use it to pause the rollout if the Lens service is down for a long time.

## 4. Data model (new tables)

```ts
// One open grant per staff at a time. A new grant replaces (closes) the previous open one.
lensReenrollGrants: defineTable({
  staffId: v.id("staff"),
  all: v.boolean(),                          // true = every pose, full head turn with replace
  poses: v.array(v.string()),                // when all=false: the poses to retake (see §7)
  note: v.optional(v.string()),
  grantedBy: v.id("staff"),
  grantedByName: v.optional(v.string()),
  grantedAt: v.number(),
  requestId: v.optional(v.id("lensReenrollRequests")), // set when it came from an approved request
  status: v.string(),                        // "open" | "completed" | "revoked"
  completedAt: v.optional(v.number()),
  revokedBy: v.optional(v.id("staff")),
  revokedAt: v.optional(v.number()),
}).index("by_staffId_status", ["staffId", "status"]).index("by_status", ["status"]),

lensReenrollRequests: defineTable({
  staffId: v.id("staff"),
  all: v.boolean(),
  poses: v.array(v.string()),
  reason: v.optional(v.string()),            // max 300 chars, trimmed
  requestedAt: v.number(),
  status: v.string(),                        // "pending" | "approved" | "rejected" | "cancelled"
  decidedBy: v.optional(v.id("staff")),
  decidedByName: v.optional(v.string()),
  decidedAt: v.optional(v.number()),
  decisionNote: v.optional(v.string()),
}).index("by_staffId_status", ["staffId", "status"]).index("by_status_requestedAt", ["status", "requestedAt"]),
```

Use the existing `lensEnrollments` and `staffFaceCaptures` for photos, unchanged.

## 5. Task rules (server decides; the apps only display)

For the signed-in staff member:

- **`task = "reenroll"`** when an open grant exists.
- **`task = "enroll"`** when **all** of these hold:
  - `selfEnrollRequired` is true,
  - the staff record has an employee code,
  - the staff member is active,
  - there are **no** live captures, and
  - there is no `lensEnrollments` row with `faceSamples > 0`.
- **Otherwise `task = null`.**

A first enrollment is complete as soon as `POST /api/lens/enroll` saves the photos, either accepted by Lens
(`enrolled`) or saved while Lens is down (`lens_pending`). Waiting for Lens still counts as done for the staff
member, because admins send pending photos later.

**Don't clear a task on a thin enrollment.** The apps only upload after the three required angles are captured
(`straight`, `slight_left`, `slight_right`), but a first enrollment or a replace-all that the server saves with fewer
than 3 photos must **not** clear the `enroll` task or complete a grant. Otherwise the staff member's "Record again"
would get 403 `NOT_ENABLED` with a one-photo enrollment. Count the live captures after the save.

An open grant **completes automatically**:
- `all = true`: when a self enrollment with `replace = true` succeeds after `grantedAt`.
- `all = false`: when every pose in `poses` has a live capture with `capturedAt > grantedAt`, saved by a
  self retake or a manager retake.

Set `status = "completed"` and `completedAt`. If it came from a request, that request stays `approved`.

## 6. Routes

All routes take `Authorization: Bearer <session token>`, like the other `/api/lens/*` routes.

All errors use the existing Lens error body: `{ "success": false, "code": "...", "error": "..." }`. Codes the apps
already handle: `FORBIDDEN` (403), `NOT_FOUND` (404), `INVALID_REQUEST` (400), `NO_EMPLOYEE_CODE`, `LENS_BUSY`,
`LENS_NOT_CONFIGURED`. New codes:
- `REENROLL_PENDING` (409): a request is already pending.
- `REENROLL_OPEN` (409): re-enroll is already enabled.
- `NOT_ENABLED` (403): a self re-enroll or retake that no grant allows.

### 6.1 `GET /api/lens/me`: the signed-in staff member's own Lens state (NEW)

Used by the Home task card, the "My face enrollment" screen, and to tell the apps the feature is deployed. A 404 on
this route means "not deployed": the apps then hide all of the new UI.

```json
{
  "success": true,
  "staffId": "j97a...",
  "employeeCode": "MG0123",
  "name": "Example Staff",
  "canManage": false,
  "selfEnrollRequired": true,
  "task": "enroll",
  "enrollment": { "faceSamples": 4, "enrolledAt": 1763452911000, "enrolledByName": "Example Staff", "lastAddedSamples": 4 },
  "captures": [
    { "captureId": "k57f...", "pose": "straight", "lensStatus": "enrolled", "capturedAt": 1763452911000,
      "capturedByName": "Example Staff", "url": "https://...signed...", "reenroll": false }
  ],
  "reenroll": {
    "grantId": "g1...", "all": false, "poses": ["slight_left"], "note": "Blurry photo",
    "grantedByName": "Admin Name", "grantedAt": 1763500000000
  },
  "request": {
    "requestId": "r1...", "status": "pending", "all": false, "poses": ["slight_left"],
    "reason": "Grew a beard", "requestedAt": 1763490000000,
    "decidedByName": null, "decidedAt": null, "decisionNote": null
  }
}
```

- **`task`:** `"enroll"`, `"reenroll"` or `null` (§5).
- **`captures`:** the caller's **own** live captures (newest first; the same shape as `GET /api/lens/captures`).
  - `url` is a short-lived image URL like today's.
  - `reenroll: true` marks a capture whose pose is in the open grant (all captures when `all = true`).
- **`reenroll`:** the open grant, or `null`.
- **`request`:** the caller's latest request.
  - Return it while it is `pending`, and for 7 days after a `rejected` decision (so the app can show "Rejected: <note>").
  - Otherwise `null`.
- **`canManage`:** super admin or `lens.reenroll`.

### 6.2 Self enroll and self retake (CHANGE existing routes)

The apps call the **existing** routes with `staffId` = the caller's own staff ID. Allow that without `lens.enroll` /
manager rights only in these cases. Otherwise 403 `NOT_ENABLED`.

| Route | Self call allowed when |
|---|---|
| `POST /api/lens/enroll` (`replace=false`) | The caller's `task` is `"enroll"` (first enrollment). |
| `POST /api/lens/enroll` (`replace=true`) | There is an open grant with `all = true`. |
| `POST /api/lens/captures/retake` | There is an open grant and the photo's `pose` is in `poses`, or `all = true`. |
| `GET /api/lens/captures?staffId=<own>` | Always (read own photos). |

Self calls must **never** delete photos (`/api/lens/captures/delete`) or Send to Lens (`/api/lens/enroll/pending`);
those stay manager-only. After a successful self call, run the completion rule in §5.

### 6.3 `POST /api/lens/reenroll/request`: staff asks for a re-enroll (NEW)

```json
{ "all": false, "poses": ["slight_left", "straight"], "reason": "Photo is blurry" }
```

- `all: true` means every photo; `poses` is then ignored.
- Otherwise `poses` must be a non-empty subset of §7.
- `reason` is optional, trimmed, max 300 characters.
- Errors:
  - 409 `REENROLL_PENDING` if one is pending.
  - 409 `REENROLL_OPEN` if re-enroll is already enabled.
  - 400 `INVALID_REQUEST` for an empty or unknown pose list.
  - 400 `NO_EMPLOYEE_CODE`.
- **Response:** `{ "success": true, "request": { ...same shape as in /me... } }`
- **Notify managers** (push + in-app notification, like other approval requests). Payload data:
  `{ "type": "lens_reenroll_request", "staffId": "..." }`.

### 6.4 `POST /api/lens/reenroll/request/cancel` (NEW)

```json
{ "requestId": "r1..." }
```

The caller's own `pending` request only. Sets `status = "cancelled"`. Response: `{ "success": true }`.

### 6.5 `GET /api/lens/reenroll/requests`: managers' queue (NEW)

Query:
- `status=pending` (default): pending requests.
- `status=all`: the last 30 days.
- `cursor`, `limit` (1-100, default 50).

```json
{
  "success": true,
  "items": [
    { "requestId": "r1...", "staffId": "j97a...", "employeeCode": "MG0123", "name": "Example Staff",
      "department": "Sales", "designation": "Executive", "photoUrl": "...",
      "all": false, "poses": ["slight_left"], "reason": "Photo is blurry",
      "requestedAt": 1763490000000, "status": "pending" }
  ],
  "nextCursor": null,
  "pendingCount": 3
}
```

Managers only; others get 403 `FORBIDDEN`.

### 6.6 `POST /api/lens/reenroll/requests/decide` (NEW)

```json
{ "requestId": "r1...", "approve": true, "note": "Go ahead" }
```

- **Approve:** create a grant with the request's `all`/`poses`, replacing any open grant. Set the request to `approved`.
  Notify the staff member: "Re-enroll enabled: retake your face photos". Payload:
  `{ "type": "lens_reenroll_enabled" }`.
- **Reject:** set the request to `rejected` with the note. Notify the staff member. Payload:
  `{ "type": "lens_reenroll_rejected" }`.
- **Response:** `{ "success": true, "grant": {...} | null }`
- **Errors:** 404 if not found; 409 if the request is no longer `pending`.

### 6.7 `POST /api/lens/reenroll/grant`: managers enable re-enroll, one or many staff (NEW)

```json
{
  "items": [
    { "staffId": "j97a...", "all": true },
    { "staffId": "k12b...", "all": false, "poses": ["straight", "more_left"] }
  ],
  "note": "New camera calibration"
}
```

- 1 to 200 items. For each staff member:
  - close any open grant (`revoked`) and create a new `open` one;
  - mark that staff member's `pending` request as `approved` (decidedBy = caller);
  - notify the staff member (`lens_reenroll_enabled`).
- **Skip and report** staff who are inactive or have no employee code.
- **Response:** `{ "success": true, "granted": 2, "skipped": [ { "staffId": "...", "reason": "NO_EMPLOYEE_CODE" } ] }`
- **Errors:** managers only (403 `FORBIDDEN`); 400 `INVALID_REQUEST` for an empty list or unknown poses.

### 6.8 `POST /api/lens/reenroll/revoke`: managers turn re-enroll off (NEW)

```json
{ "staffIds": ["j97a...", "k12b..."] }
```

Closes those staff members' open grants (`revoked`). Response: `{ "success": true, "revoked": 2 }`. Managers only.

### 6.9 Changes to existing manager routes

- **`GET /api/lens/staff`** (the staff directory in the app):
  - Managers only. Others get 403 `FORBIDDEN`.
  - Add to each item:
    - `"reenroll"`: the open grant, same shape as in `/me`, or `null`;
    - `"reenrollRequest"`: the pending request, same shape as in `/me`, or `null`.
  - Add to the response: `"pendingRequestCount": <int>`.
  - Optional query `filter=reenroll_open|reenroll_requested|not_enrolled`, for quick management.
- **`GET /api/lens/captures?staffId=...`:**
  - Allowed for managers (any staff) and for the staff member themselves.
  - Add `"reenroll"` (open grant or `null`) and `"reenrollRequest"` (pending or `null`).
  - Add `"reenroll": true|false` on each capture.

## 7. Poses

| Key | Head turn | Required |
|---|---|---|
| `straight` | looking at the camera | yes |
| `slight_left` / `slight_right` | 15-30° | yes |
| `more_left` / `more_right` | 45-50° | optional |

A grant or request pose list holds these keys. On the app, "Selected photos" means the poses of the photos a manager
(or the staff member, when requesting) ticked. A pose without a photo yet can be enabled too, so a missing optional
angle can be captured.

## 8. Web UI to build

1. **IAM:** add `lens.reenroll`: **Lens → Re-enroll management**, with the description "See every staff member's
   Lens face enrollment, enable re-enroll, approve requests."
2. **Staff profile → Face Recognition ("Captured from the app"):**
   - Visible to managers and to the staff member themselves only. Today anyone who can view staff sees it.
   - Managers get:
     - a checkbox on each photo and **Enable re-enroll for selected**;
     - **Enable re-enroll for all photos**;
     - **Turn off re-enroll** when one is open;
     - the open grant / pending request shown as a banner.
3. **Lens page (super admin web) or HR → Lens Enrollment:**
   - **Staff list** with status chips: Enrolled · N photos / Waiting for Lens / Not enrolled / Re-enroll on /
     Re-enroll requested. Add a search box and a filter matching `filter=`.
   - **Multi-select:** checkboxes plus a select-all on the current page. The bulk action **Enable re-enroll (all
     photos)** calls `/api/lens/reenroll/grant` with `all: true` for each selected staff member, after a confirm that
     shows the count. Add bulk **Turn off re-enroll** too.
   - **Requests tab:** a pending count badge and rows with photo, name, code, the photos asked for ("All photos" or
     the pose names), reason and time. Each row has **Approve** / **Reject**, and Reject takes an optional note.
4. **Notifications:** route the three `type`s above to the Lens page (managers) or show a plain message (staff on web).

## 9. What the apps do (for reference and testing)

### Every staff member (Android + iOS)

- **On Home**, the app calls `GET /api/lens/me` (cached). When `task` is set, a card is pinned at the top of Home and
  can't be dismissed:
  - "Enroll your face for Lens" (`enroll`), or
  - "Re-enroll your face photos" (`reenroll`).
- **Apps → HR → Lens** opens **My face enrollment** for non-managers. It shows:
  - their photos and status;
  - **Enroll my face** (first time; full guided head turn);
  - when re-enroll is enabled:
    - **Re-enroll all photos** (full head turn with replace), or
    - **Retake** on each enabled photo (single-angle capture);
  - **Request re-enroll**, when nothing is open or pending. It opens a sheet: pick All photos or tick photos, add an
    optional reason;
  - the pending request status with **Cancel request**, and the last rejection note.

### Managers

- **The staff list:**
  - Status chips, including "Re-enroll on" / "Re-enroll requested".
  - A **Select** mode (multi-select staff) with **Enable re-enroll (all photos)** and **Turn off re-enroll**.
  - A **Requests (N)** button opening the requests queue, with Approve / Reject.
- **A staff member's photos:** a **Select** mode (tick photos) with **Enable re-enroll for selected**, plus **Enable
  re-enroll for all photos** and **Turn off re-enroll**. The existing Send to Lens / retake / delete stay as they are.

### Until this backend is deployed

`/api/lens/me` returns 404, so the apps:
- show no Home task;
- show no self screen;
- don't show the new manager buttons.

Managers keep today's Lens Enrollment screens. **Today's `lens.enroll` holders also keep the staff list**, so HR doesn't
lose access the moment the app updates. Once `/api/lens/me` answers, the app switches to the new rule: super admin or
`lens.reenroll` sees everyone, everyone else sees only themselves. Grant `lens.reenroll` to the HR/security people who
should keep managing enrollments **before or right after deploying**.

## 11. Also check: the Lens service address

The Lens CCTV service moved to a new Runpod pod. The server's Lens enrollment still defaults to the **old, dead** pod
(`https://pwarj6nfow73gc-8000.proxy.runpod.net`). On the production Convex deployment, set:

```bash
npx convex env set LENS_API_BASE_URL https://gyhipb53qrwl4x-8000.proxy.runpod.net
```

Without it, every enrollment is only saved as "Waiting for Lens". The Lens web page also needs the next.js env:
- `CCTV_API_URL` (the same host);
- `CCTV_WEBRTC_URL` (port 8889 of the same pod);
- `CCTV_HLS_URL` (port 8888).

The keys are shared separately; never put them in code, tickets or this document.

**Known issue, not part of this task:** `app/api/cctv/access/route.ts` sends `wsToken: CCTV_API_KEY` (the service
master key) to super admins' browsers. The pod also accepts a signed live token (`signCctvToken("live", liveTtl)`).
The business has deferred this fix.

## 10. Test checklist (backend)

1. **First enrollment, task clears:** a staff member with no photos gets `task: "enroll"`. After
   `POST /api/lens/enroll` (self, `replace=false`) saves ≥3 photos, `/me` returns `task: null`, even if Lens was down
   (`lens_pending`).
2. **No self re-enroll without a grant:** with `task: null`, a self `POST /api/lens/enroll` or `/captures/retake`
   gives 403 `NOT_ENABLED`.
3. **Request → reject:** a request appears in `/reenroll/requests` with `pendingCount`. Reject puts it in `/me` as
   `rejected` with the note.
4. **Request → approve (selected poses):**
   - Approve with poses `[slight_left]` gives `task: "reenroll"`.
   - A self retake of `slight_right` gives 403.
   - A self retake of `slight_left` succeeds, the grant completes, and the task clears.
5. **Bulk grant:** a grant for 3 staff with `all: true` gives each of them `task: "reenroll"`. A self `enroll` with
   `replace=true` completes it.
6. **Revoke:** clears the task.
7. **Visibility:** non-managers get 403 from `/api/lens/staff` and from `/api/lens/captures` for other staff.
8. **`lens.reenroll` = super admin:** a user holding `lens.reenroll` (not super admin) can do everything a super admin
   can here.
9. **Rollout switch:** `lens.selfEnrollRequired = "false"` hides first-enrollment tasks but keeps re-enroll tasks.
