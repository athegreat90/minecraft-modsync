/** Wire models of the `/ui/api` administration API. They mirror the server DTOs and carry no behaviour. */

export type PublicationPolicy = 'MANUAL' | 'TRUSTED_AUTO' | 'REVIEW_UNKNOWN';

export type Classification =
  | 'SERVER_ONLY'
  | 'CLIENT_REQUIRED'
  | 'CLIENT_OPTIONAL'
  | 'CLIENT_ONLY'
  | 'BOTH_REQUIRED'
  | 'UNKNOWN';

export interface ServerInfo {
  readonly id: string;
  readonly name: string;
  readonly minecraftVersion: string;
  readonly loader: string;
  readonly loaderVersion: string | null;
  readonly inventoryAt: string | null;
  readonly publishedRevision: number | null;
  readonly inventoryStale: boolean;
}

export interface ServerRow {
  readonly info: ServerInfo;
  readonly policy: PublicationPolicy;
}

export type UserCreatedStatus = 'EXCLUDED' | 'CLASSIFICATION_REQUIRED' | 'INCOMPATIBLE';

/** How a scanned file relates to the user-created mods registry. */
export interface UserCreatedState {
  readonly registrationId: number;
  readonly global: boolean;
  readonly status: UserCreatedStatus;
}

export type Provider = 'MODRINTH' | 'CURSEFORGE';

/** `DISABLED`, else how the latest CurseForge request went. */
export type CurseForgeStatus = 'DISABLED' | 'OK' | 'UNAUTHORIZED' | 'RATE_LIMITED' | 'UNAVAILABLE';

export interface EntryRow {
  readonly fileName: string;
  readonly sha512: string;
  readonly shortHash: string;
  readonly classification: Classification | null;
  readonly modIds: readonly string[];
  readonly modVersion: string | null;
  readonly userCreated: UserCreatedState | null;
  /** Provider that verified this exact file, if any. */
  readonly provider: Provider | null;
  /** Official page of that project, if known. */
  readonly projectUrl: string | null;
  readonly autoResolved: boolean;
  /** Why a file without a classification is still open, or `APPROVED`. */
  readonly reviewState: ReviewState;
}

/** `NEEDS_REVIEW`: a person must classify it. `PENDING_PROVIDER` and `AWAITING_EVALUATION`: automatic publication is still to settle it. */
export type ReviewState = 'APPROVED' | 'NEEDS_REVIEW' | 'PENDING_PROVIDER' | 'AWAITING_EVALUATION';

/** A project that may be an unidentified file. A CurseForge slug starts with `curseforge:`. */
export interface Candidate {
  readonly slug: string;
  readonly title: string;
  readonly description: string;
  readonly url: string;
  readonly matchesModId: boolean;
  readonly exactFile: boolean;
  readonly provider: Provider;
}

export interface Suggestions {
  readonly candidates: readonly Candidate[];
  readonly advisorEnabled: boolean;
}

/** Claude's pick among the candidates, or none. */
export interface Advice {
  readonly slug: string | null;
  readonly reason: string;
}

export interface ManifestRow {
  readonly fileName: string;
  readonly projectId: string;
  readonly versionId: string;
  readonly classification: Classification;
  readonly provider: Provider | 'UNKNOWN';
  readonly projectUrl: string | null;
  /** Players have to get the file themselves. */
  readonly manualDownload: boolean;
}

export interface CoverageRow {
  readonly instanceId: string;
  readonly instanceName: string;
  readonly status: string;
  readonly appliedRevision: number | null;
  readonly verifiedAt: string | null;
  readonly missingCount: number;
}

export interface ServerCoverage {
  readonly serverId: string;
  readonly manifestRevision: number;
  readonly rows: readonly CoverageRow[];
}

export interface PublicationRecord {
  readonly id: number;
  readonly scanId: string;
  readonly policy: PublicationPolicy;
  readonly outcome: string;
  readonly revision: number | null;
  readonly detail: string;
  readonly actor: string;
  readonly createdAt: string;
}

export interface ServerPage {
  readonly info: ServerInfo;
  readonly policy: PublicationPolicy;
  readonly entries: readonly EntryRow[];
  readonly unreviewed: number;
  /** Files without an approval that automatic publication is still to settle. */
  readonly pending: number;
  readonly manifestRevision: number | null;
  readonly manifest: readonly ManifestRow[];
  readonly coverage: ServerCoverage | null;
  readonly history: readonly PublicationRecord[];
  readonly curseForgeStatus: CurseForgeStatus;
}

export interface UserSummary {
  readonly id: string;
  readonly username: string;
  readonly role: 'ADMIN' | 'CLIENT';
  readonly enabled: boolean;
  readonly manageable: boolean;
}

export interface UserPage {
  readonly users: readonly UserSummary[];
  readonly page: number;
  readonly totalPages: number;
  readonly total: number;
}

export interface UserDetail {
  readonly user: UserSummary;
  readonly activeDevices: number;
}

export interface UserFilter {
  readonly q: string;
  readonly role: '' | 'ADMIN' | 'CLIENT';
  readonly status: '' | 'enabled' | 'disabled';
  readonly page: number;
}

export interface Problem {
  readonly code: string;
  readonly message: string;
}

export const POLICIES: readonly PublicationPolicy[] = ['MANUAL', 'TRUSTED_AUTO', 'REVIEW_UNKNOWN'];

export const CLASSIFICATIONS: readonly Exclude<Classification, 'UNKNOWN'>[] = [
  'SERVER_ONLY',
  'CLIENT_REQUIRED',
  'CLIENT_OPTIONAL',
  'CLIENT_ONLY',
  'BOTH_REQUIRED',
];

export interface ProvidersView {
  readonly providers: readonly string[];
}

export interface IdentitiesView {
  readonly linked: readonly string[];
  readonly available: readonly string[];
}

export interface LinkStart {
  readonly authorizationUrl: string;
}

export interface UserCreatedMod {
  readonly id: number;
  readonly serverId: string | null;
  readonly loader: string;
  readonly modIds: readonly string[];
  readonly displayName: string;
  readonly sourceRepository: string | null;
  readonly classification: Classification | null;
  readonly enabled: boolean;
  readonly lastSeenVersion: string | null;
  readonly lastSeenAt: string | null;
  readonly notes: string | null;
  readonly updatedBy: string;
  readonly updatedAt: string;
}

export interface UserCreatedSummary {
  readonly total: number;
  readonly enabled: number;
}

export interface UserCreatedFilter {
  readonly q: string;
  readonly enabled: '' | 'true' | 'false';
  readonly sort: 'name' | 'updated';
  readonly page: number;
}

export interface RegisterUserCreated {
  readonly serverId: string;
  readonly sha512: string;
  readonly displayName: string;
  readonly global: boolean;
  readonly classification?: Classification;
  readonly sourceRepository?: string;
  readonly notes?: string;
}

export interface BulkRegister {
  readonly serverId: string;
  readonly files: readonly { readonly sha512: string; readonly displayName: string }[];
  readonly global: boolean;
  readonly classification?: Classification;
}

export interface BulkResult {
  readonly registered: number;
  readonly failures: readonly { readonly sha512: string; readonly reason: string }[];
}

/** Absent fields stay unchanged; `UNKNOWN` clears the classification and a blank text clears that field. */
export interface UpdateUserCreated {
  readonly displayName?: string;
  readonly classification?: Classification;
  readonly sourceRepository?: string;
  readonly notes?: string;
  readonly enabled?: boolean;
}
