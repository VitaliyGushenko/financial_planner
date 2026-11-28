import { Injectable, computed, inject } from '@angular/core';
import { Timestamp, deleteField, doc, getDoc, increment, serverTimestamp, setDoc, updateDoc, writeBatch } from '@angular/fire/firestore';

import { Transaction, TransactionDraft } from './models';
import { ImportDraft } from './import';
import { round2 } from './money';
import { todayKey } from './day-key';
import { UserCollectionService } from './user-collection.service';

/**
 * Разовые операции. Прошлые (и сегодняшние) при записи сразу меняют
 * балансы счетов; будущие — нет, они живут в проекции (календарь,
 * советчик) и попадают в балансы только после подтверждения пользователем
 * (карточка «Ожидают подтверждения» на дашборде).
 */
@Injectable({ providedIn: 'root' })
export class TransactionsService extends UserCollectionService<Transaction> {
  protected get collectionName(): string {
    return 'transactions';
  }

  /** Операции: свежие сверху (по дате, затем по времени создания). */
  readonly transactions = computed(() =>
    [...this.items()].sort((a, b) => b.date.localeCompare(a.date) || this.byCreated(b) - this.byCreated(a)),
  );

  /** Подтверждённые операции — то, что показывается в журнале. */
  readonly real = computed(() => this.transactions().filter((t) => t.applied !== false));

  constructor() {
    super();
  }

  async add(draft: TransactionDraft): Promise<void> {
    if (!this.isReady) {
      return;
    }
    const applied = draft.date <= todayKey();
    const ref = doc(this.colRef());
    const batch = writeBatch(this.firestore);
    batch.set(ref, { ...draft, applied, createdAt: serverTimestamp() });
    if (applied) {
      await this.applyDeltas(batch, draft, +1);
    }
    await batch.commit();
  }

  async update(id: string, draft: TransactionDraft): Promise<void> {
    const old = this.items().find((t) => t.id === id);
    if (!old || !this.isReady) {
      return;
    }
    const applied = draft.date <= todayKey();
    const batch = writeBatch(this.firestore);
    // Сохраняем метаданные банковского пуша: редактирование категории/правила
    // не должно превращать операцию в «ручную».
    batch.set(this.docRef(id), {
      ...draft,
      applied,
      createdAt: old.createdAt ?? serverTimestamp(),
      ...(old.source ? { source: old.source } : {}),
      ...(old.sourceId ? { sourceId: old.sourceId } : {}),
      ...(old.rawText ? { rawText: old.rawText } : {}),
      ...(old.merchant ? { merchant: old.merchant } : {}),
      ...(old.cardMask ? { cardMask: old.cardMask } : {}),
    });
    if (old.applied) {
      await this.applyDeltas(batch, old, -1);
    }
    if (applied) {
      await this.applyDeltas(batch, draft, +1);
    }
    await batch.commit();
  }

  async remove(id: string): Promise<void> {
    const old = this.items().find((t) => t.id === id);
    if (!old || !this.isReady) {
      return;
    }
    const batch = writeBatch(this.firestore);
    batch.delete(this.docRef(id));
    if (old.applied) {
      await this.applyDeltas(batch, old, -1);
    }
    await batch.commit();
  }

  /** Возвращает удалённую операцию (кнопка «Отменить»): тот же документ и те же балансы. */
  async restore(tx: Transaction): Promise<void> {    if (!this.isReady) {
      return;
    }
    const applied = tx.applied ?? tx.date <= todayKey();
    const batch = writeBatch(this.firestore);
    batch.set(this.docRef(tx.id), {
      kind: tx.kind,
      amount: tx.amount,
      accountId: tx.accountId,
      toAccountId: tx.toAccountId,
      categoryId: tx.categoryId,
      subcategoryId: tx.subcategoryId,
      date: tx.date,
      note: tx.note,
      applied,
      ruleId: tx.ruleId,
      createdAt: tx.createdAt ?? serverTimestamp(),
      ...(tx.source ? { source: tx.source } : {}),
      ...(tx.sourceId ? { sourceId: tx.sourceId } : {}),
      ...(tx.rawText ? { rawText: tx.rawText } : {}),
      ...(tx.merchant ? { merchant: tx.merchant } : {}),
      ...(tx.cardMask ? { cardMask: tx.cardMask } : {}),
    });
    if (applied) {
      await this.applyDeltas(batch, tx, +1);
    }
    await batch.commit();
  }

  /**
   * Импорт пачки операций из CSV. Флаг `applied` берём из файла: плановая
   * строка не должна молча стать проведённой. Возвращает id для отката.
   */
  async importDrafts(drafts: readonly ImportDraft[]): Promise<Array<{ id: string; draft: ImportDraft }>> {
    if (!this.isReady || drafts.length === 0) {
      return [];
    }
    const created: Array<{ id: string; draft: ImportDraft }> = [];

    for (let start = 0; start < drafts.length; start += 80) {
      const chunk = drafts.slice(start, start + 80);
      const batch = writeBatch(this.firestore);
      for (const draft of chunk) {
        const ref = doc(this.colRef());
        const { applied, ...data } = draft;
        batch.set(ref, { ...data, applied, createdAt: serverTimestamp() });
        if (applied) {
          await this.applyDeltas(batch, draft, +1);
        }
        created.push({ id: ref.id, draft });
      }
      await batch.commit();
    }

    return created;
  }

  /** Откат импорта: удаляет созданные операции и разворачивает балансы. */
  async undoImport(entries: readonly { id: string; draft: ImportDraft }[]): Promise<void> {
    if (!this.isReady || entries.length === 0) {
      return;
    }
    for (let start = 0; start < entries.length; start += 80) {
      const batch = writeBatch(this.firestore);
      for (const entry of entries.slice(start, start + 80)) {
        batch.delete(this.docRef(entry.id));
        if (entry.draft.applied) {
          await this.applyDeltas(batch, entry.draft, -1);
        }
      }
      await batch.commit();
    }
  }

  /**
   * Назначить категорию уже записанной операции. Балансы не меняются —
   * категория на суммы не влияет, поэтому пишем только два поля.
   */
  async setCategory(id: string, categoryId?: string, subcategoryId?: string): Promise<void> {
    if (!this.isReady) {
      return;
    }
    await updateDoc(this.docRef(id), {
      categoryId: categoryId ?? deleteField(),
      subcategoryId: subcategoryId ?? deleteField(),
    });
  }

  /** Массовая разметка после применения правил: одна пачка на 400 операций. */
  async setCategoriesBulk(
    assignments: readonly { id: string; categoryId: string; subcategoryId?: string }[],
  ): Promise<number> {
    if (!this.isReady || assignments.length === 0) {
      return 0;
    }
    let applied = 0;
    for (let start = 0; start < assignments.length; start += 400) {
      const batch = writeBatch(this.firestore);
      for (const item of assignments.slice(start, start + 400)) {
        batch.update(this.docRef(item.id), {
          categoryId: item.categoryId,
          subcategoryId: item.subcategoryId ?? deleteField(),
        });
        applied += 1;
      }
      await batch.commit();
    }
    return applied;
  }

  /** Создаёт операцию из вхождения повторяющегося правила (кнопка «Записать»/подтверждение). */
  async recordFromRule(
    rule: {
      ruleId?: string;
      kind: TransactionDraft['kind'];
      amount: number;
      accountId: string;
      toAccountId?: string;
      categoryId?: string;
      subcategoryId?: string;
      note?: string;
    },
    dateKey: string,
  ): Promise<void> {
    await this.add({
      kind: rule.kind,
      amount: rule.amount,
      accountId: rule.accountId,
      toAccountId: rule.toAccountId,
      categoryId: rule.categoryId,
      subcategoryId: rule.subcategoryId,
      date: dateKey,
      note: rule.note,
      ruleId: rule.ruleId,
    });
  }

  /**
   * Подтверждение плановой операции, чья дата наступила: фиксируем
   * фактическую сумму и доначисляем её к балансам счетов.
   */
  async confirm(txId: string, actualAmount: number): Promise<void> {
    const old = this.items().find((t) => t.id === txId);
    if (!old || old.applied || !this.isReady) {
      return;
    }
    const amount = round2(actualAmount);
    const batch = writeBatch(this.firestore);
    batch.update(this.docRef(txId), { amount, applied: true });
    await this.applyDeltas(batch, { ...old, amount }, +1);
    await batch.commit();
  }

  /**
   * Влияние операции на балансы счетов. sign=1 — применить, sign=-1 — отменить.
   * Перевод двигает деньги между своими счетами (на общий баланс не влияет).
   * Если счёт был удалён, корректировка баланса пропускается — иначе весь
   * пакет падает с «No document to update» и операция не сохраняется.
   */
  private async applyDeltas(
    batch: ReturnType<typeof writeBatch>,
    tx: Pick<TransactionDraft, 'kind' | 'amount' | 'accountId' | 'toAccountId'>,
    sign: 1 | -1,
  ): Promise<void> {
    if (tx.kind === 'transfer') {
      await this.applyDelta(batch, tx.accountId, -sign * tx.amount);
      if (tx.toAccountId) {
        await this.applyDelta(batch, tx.toAccountId, sign * tx.amount);
      }
      return;
    }
    const factor = tx.kind === 'income' ? 1 : -1;
    await this.applyDelta(batch, tx.accountId, sign * factor * tx.amount);
  }

  private async applyDelta(
    batch: ReturnType<typeof writeBatch>,
    accountId: string | undefined,
    delta: number,
  ): Promise<void> {
    if (!accountId || !delta) {
      return;
    }
    const ref = doc(this.firestore, 'users', this.uid, 'accounts', accountId);
    const snap = await getDoc(ref);
    if (!snap.exists()) {
      return;
    }
    batch.update(ref, { balance: increment(round2(delta)) });
  }

  private byCreated(t: Transaction): number {
    return t.createdAt instanceof Timestamp ? t.createdAt.toMillis() : 0;
  }
}
