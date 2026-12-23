import { HttpClient, HttpErrorResponse, HttpParams } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable, TimeoutError } from 'rxjs';
import {
  Advice,
  BulkRegister,
  BulkResult,
  Classification,
  IdentitiesView,
  JobAction,
  LinkStart,
  ManualPreview,
  ModUpdateJobs,
  ModUpdatePreview,
  ModUpdateView,
  Problem,
  ProvidersView,
  PublicationPolicy,
  RegisterUserCreated,
  ReleaseChannel,
  ServerPage,
  ServerRow,
  Suggestions,
  UpdateChoice,
  UpdateUserCreated,
  UserCreatedFilter,
  UserCreatedMod,
  UserCreatedSummary,
  UserDetail,
  UserFilter,
  UserPage,
} from './models';

const BASE = '/ui/api';

/** Result of a user command that was applied. */
export interface CommandDone {
  readonly userId: string;
}

/**
 * Typed client of the `/ui/api` administration API.
 *
 * It only moves data: every authorization, validation and business decision is made by the server.
 */
@Injectable({ providedIn: 'root' })
export class AdminApi {
  private readonly http = inject(HttpClient);

  /** Lists all servers with their publication policy. */
  overview(): Observable<ServerRow[]> {
    return this.http.get<ServerRow[]>(`${BASE}/overview`);
  }

  /** Loads one server page. */
  server(id: string): Observable<ServerPage> {
    return this.http.get<ServerPage>(`${BASE}/servers/${encodeURIComponent(id)}`);
  }

  /** Changes the automatic publication policy of a server. */
  setPolicy(id: string, policy: PublicationPolicy): Observable<unknown> {
    return this.http.put(`${BASE}/servers/${encodeURIComponent(id)}/publication-policy`, { policy });
  }

  /** Approves the classification of one scanned artifact. */
  classify(id: string, sha512: string, classification: Classification, reason: string): Observable<unknown> {
    return this.http.put(`${BASE}/servers/${encodeURIComponent(id)}/classification`, {
      sha512,
      classification,
      reason,
    });
  }

  /** Searches Modrinth for likely projects of an unidentified file. */
  suggestions(id: string, sha512: string): Observable<Suggestions> {
    return this.http.get<Suggestions>(`${BASE}/servers/${encodeURIComponent(id)}/entries/${encodeURIComponent(sha512)}/suggestions`);
  }

  /** Asks Claude to compare them; sends file details to Anthropic and is billed. */
  advise(id: string, sha512: string): Observable<Advice> {
    return this.http.post<Advice>(`${BASE}/servers/${encodeURIComponent(id)}/entries/${encodeURIComponent(sha512)}/suggestions/advice`, {});
  }

  /** Requests re-evaluation of automatic publication. */
  reevaluate(id: string): Observable<unknown> {
    return this.http.post(`${BASE}/servers/${encodeURIComponent(id)}/reevaluate`, {});
  }

  /** Shows what publishing the accepted inventory by hand would do; nothing is published. */
  previewPublication(id: string): Observable<ManualPreview> {
    return this.http.post<ManualPreview>(`${BASE}/servers/${encodeURIComponent(id)}/manual-publication/preview`, {});
  }

  /** Publishes a confirmed preview; the server refuses it once anything it was built from changed. */
  publishPreview(id: string, previewId: string): Observable<{ readonly revision: number }> {
    return this.http.post<{ readonly revision: number }>(`${BASE}/servers/${encodeURIComponent(id)}/manual-publication/publish`, { previewId });
  }

  /** Result of the last update check of a server; no mod provider is contacted. */
  modUpdates(id: string): Observable<ModUpdateView> {
    return this.http.get<ModUpdateView>(this.updatesUrl(id));
  }

  /** Starts an update check in the background; `force` ignores cached provider answers. */
  checkModUpdates(id: string, force: boolean): Observable<unknown> {
    return this.http.post(`${this.updatesUrl(id)}/check`, { force });
  }

  /** Dry run of a selection; no Minecraft file is touched. */
  previewModUpdates(id: string, choices: readonly UpdateChoice[], channel: ReleaseChannel): Observable<ModUpdatePreview> {
    return this.http.post<ModUpdatePreview>(`${this.updatesUrl(id)}/plans`, { choices, channel });
  }

  /** Update jobs of a server and whether it accepts new ones. */
  modUpdateJobs(id: string): Observable<ModUpdateJobs> {
    return this.http.get<ModUpdateJobs>(`${this.updatesUrl(id)}/jobs`);
  }

  /** Allows or forbids changing the mods of a server. */
  allowModUpdates(id: string, enabled: boolean): Observable<unknown> {
    return this.http.put(`${this.updatesUrl(id)}/enabled`, { enabled });
  }

  /** Approves a previewed plan; repeating the same key never creates a second job. */
  approveModUpdate(id: string, planId: string, idempotencyKey: string): Observable<unknown> {
    return this.http.post(`${this.updatesUrl(id)}/jobs`, { planId, idempotencyKey });
  }

  /** Cancels a job, closes one that needs a person, or restores the files it replaced. */
  modUpdateJobAction(id: string, jobId: string, action: JobAction, idempotencyKey: string): Observable<unknown> {
    const body = action === 'rollback' ? { idempotencyKey } : {};
    return this.http.post(`${this.updatesUrl(id)}/jobs/${encodeURIComponent(jobId)}/${action}`, body);
  }

  private updatesUrl(id: string): string {
    return `${BASE}/servers/${encodeURIComponent(id)}/mod-updates`;
  }

  /** Searches the user list. */
  userCreated(filter: UserCreatedFilter): Observable<UserCreatedMod[]> {
    let params = new HttpParams().set('page', filter.page).set('sort', filter.sort);
    if (filter.q) {
      params = params.set('q', filter.q);
    }
    if (filter.enabled) {
      params = params.set('enabled', filter.enabled);
    }
    return this.http.get<UserCreatedMod[]>(`${BASE}/user-created-mods`, { params });
  }

  userCreatedMod(id: number): Observable<UserCreatedMod> {
    return this.http.get<UserCreatedMod>(`${BASE}/user-created-mods/${id}`);
  }

  userCreatedSummary(): Observable<UserCreatedSummary> {
    return this.http.get<UserCreatedSummary>(`${BASE}/user-created-mods/summary`);
  }

  registerUserCreated(body: RegisterUserCreated): Observable<UserCreatedMod> {
    return this.http.post<UserCreatedMod>(`${BASE}/user-created-mods`, body);
  }

  bulkRegisterUserCreated(body: BulkRegister): Observable<BulkResult> {
    return this.http.post<BulkResult>(`${BASE}/user-created-mods/bulk`, body);
  }

  updateUserCreated(id: number, body: UpdateUserCreated): Observable<UserCreatedMod> {
    return this.http.patch<UserCreatedMod>(`${BASE}/user-created-mods/${id}`, body);
  }

  disableUserCreated(id: number): Observable<UserCreatedMod> {
    return this.http.post<UserCreatedMod>(`${BASE}/user-created-mods/${id}/disable`, {});
  }

  removeUserCreated(id: number): Observable<UserCreatedMod> {
    return this.http.delete<UserCreatedMod>(`${BASE}/user-created-mods/${id}`);
  }

  users(filter: UserFilter): Observable<UserPage> {
    let params = new HttpParams().set('page', filter.page);
    if (filter.q) {
      params = params.set('q', filter.q);
    }
    if (filter.role) {
      params = params.set('role', filter.role);
    }
    if (filter.status) {
      params = params.set('status', filter.status);
    }
    return this.http.get<UserPage>(`${BASE}/users`, { params });
  }

  /** Loads one account. */
  user(id: string): Observable<UserDetail> {
    return this.http.get<UserDetail>(`${BASE}/users/${encodeURIComponent(id)}`);
  }

  /** Creates a CLIENT account. */
  createUser(username: string, password: string, confirmation: string): Observable<CommandDone> {
    return this.http.post<CommandDone>(`${BASE}/users`, { username, password, confirmation });
  }

  /** Runs a parameterless account command: disable, enable or revoke-sessions. */
  command(id: string, action: 'disable' | 'enable' | 'revoke-sessions'): Observable<CommandDone> {
    return this.http.post<CommandDone>(`${BASE}/users/${encodeURIComponent(id)}/${action}`, {});
  }

  /** Resets a password and ends the account's credentials and sessions. */
  resetPassword(id: string, password: string, confirmation: string): Observable<CommandDone> {
    return this.http.post<CommandDone>(`${BASE}/users/${encodeURIComponent(id)}/password`, {
      password,
      confirmation,
    });
  }

  /** Permanently revokes every device of an account. */
  revokeDevices(id: string): Observable<CommandDone> {
    return this.http.post<CommandDone>(`${BASE}/users/${encodeURIComponent(id)}/revoke-devices`, {
      confirm: true,
    });
  }

  /** Lists the sign-in providers the server has configured; public, used by the login page. */
  providers(): Observable<ProvidersView> {
    return this.http.get<ProvidersView>(`${BASE}/sso/providers`);
  }

  /** Lists the providers linked to the signed-in account and those that can be linked. */
  identities(): Observable<IdentitiesView> {
    return this.http.get<IdentitiesView>(`${BASE}/me/identities`);
  }

  /** Prepares linking a provider; the caller then opens the returned authorization path. */
  startLink(provider: string): Observable<LinkStart> {
    return this.http.post<LinkStart>(`${BASE}/me/identities/${encodeURIComponent(provider)}/link`, {});
  }

  /** Removes a provider link from the signed-in account. */
  unlink(provider: string): Observable<unknown> {
    return this.http.delete(`${BASE}/me/identities/${encodeURIComponent(provider)}`);
  }
}

/** Cause and next action for the typed provider codes; any other code keeps the server's own message. */
const PROVIDER_PROBLEMS: ReadonlyMap<string, string> = new Map([
  ['PROVIDER_NOT_FOUND', 'Unknown provider project: the mod provider could not find it. Check or choose another project before trying again.'],
  ['PROVIDER_ERROR', 'The mod provider did not return a usable response. Check the project, then try again.'],
  ['PROVIDER_RATE_LIMITED', 'The mod provider rate limit was reached. Wait before trying again.'],
  ['PROVIDER_TIMEOUT', 'The mod provider did not answer in time. Try again.'],
  ['PROVIDER_UNAVAILABLE', 'The mod provider is temporarily unavailable. Try again later.'],
]);

/** Turns any failed request into a message that is safe to show to an administrator. */
export function describeError(error: unknown): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as Partial<Problem> | null;
    if (body && typeof body.message === 'string') {
      return PROVIDER_PROBLEMS.get(body.code ?? '') ?? body.message;
    }
    if (error.status === 403) {
      return 'The server refused the request.';
    }
    if (error.status === 409) {
      return 'The server is in maintenance mode; changes are paused.';
    }
    if (error.status === 404) {
      return 'That item no longer exists.';
    }
  }
  if (error instanceof TimeoutError) {
    return 'The server took too long to answer. Try again.';
  }
  return 'Something went wrong. Try again.';
}
