import { ChangeDetectionStrategy, Component, OnInit, inject, signal } from '@angular/core';
import { RouterLink } from '@angular/router';
import { AdminApi, describeError } from '../../core/api/admin-api';
import { ServerRow, UserCreatedSummary } from '../../core/api/models';
import { LabelPipe } from '../../shared/format/format';

/** Server overview: one card per Minecraft server with its publication policy and inventory freshness. */
@Component({
  selector: 'ms-overview',
  imports: [RouterLink, LabelPipe],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './overview.html',
})
export class Overview implements OnInit {
  private readonly api = inject(AdminApi);

  /** Rows once loaded; `null` while loading. */
  protected readonly servers = signal<readonly ServerRow[] | null>(null);
  /** Message shown when loading failed. */
  protected readonly error = signal('');
  protected readonly mine = signal<UserCreatedSummary | null>(null);

  ngOnInit(): void {
    // The counters are secondary: if they cannot be read, the server list still shows.
    this.api.userCreatedSummary().subscribe({ next: (summary) => this.mine.set(summary), error: () => this.mine.set(null) });
    this.api.overview().subscribe({
      next: (rows) => this.servers.set(rows),
      error: (failure: unknown) => this.error.set(describeError(failure)),
    });
  }
}
