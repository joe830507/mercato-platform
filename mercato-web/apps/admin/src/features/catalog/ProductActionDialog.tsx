import { Alert, Anchor, Button, Group, Modal, Stack, Text, TextInput } from '@mantine/core';
import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useEffectEvent, useRef, useState } from 'react';
import { Link } from 'react-router';
import { useApi } from '../../api/context';
import { pages } from '../../app/pages';
import { ApiErrorAlert } from '../../shared/ApiErrorAlert';
import { ReasonField } from '../../shared/ReasonField';
import { reasonSchema } from '../../shared/reason';
import { CatalogError, detailKey, saveAction, type Detail, type ProductAction } from './api';
import { Comparison } from './Comparison';
import { SpecFields } from './ProductFields';
import { compareAction, initialSpecs, labels, messages, money, success } from './productActions';
import { toSkus, validateSpecs, validPrice, type Errors } from './productForm';
import { useUnsaved } from './useUnsaved';

type Props = {
  original: Detail;
  action: ProductAction;
  allowed: boolean;
  reload: () => Promise<Detail>;
  close: (notice?: string, error?: boolean) => void;
  editImages?: () => void;
};
type Review = { cause: 'network' | 'version'; latest?: Detail; error?: unknown };

export function ProductActionDialog({
  original,
  action,
  allowed,
  reload,
  close,
  editImages,
}: Props) {
  const { kind, sku } = action;
  const api = useApi();
  const client = useQueryClient();
  const [confirmed, setConfirmed] = useState(original);
  const [initial] = useState(() => initialSpecs(original, action));
  const [specs, setSpecs] = useState(initial);
  const [reason, setReason] = useState('');
  const [errors, setErrors] = useState<Errors>({});
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState<CatalogError>();
  const [review, setReview] = useState<Review>();
  const editing = kind === 'add' || kind === 'edit';
  const required = kind === 'archive' || kind === 'unpublish';
  const input = toSkus(specs)[0]!;
  const price = specs.rows[0]!.price;

  const comparison = review?.latest && compareAction(original, review.latest, action, input);
  const matched = review?.cause === 'network' && comparison?.matched;
  const locked = matched || !comparison?.applicable;
  const { canLeave } = useUnsaved(
    !matched && (!!reason || JSON.stringify(initial) !== JSON.stringify(specs)),
  );
  const label = labels[kind];
  const title =
    editing || kind === 'price'
      ? label + '：' + (kind === 'edit' ? sku.skuCode : original.title)
      : label + ' ' + (sku ? '「' + (sku.specName || sku.skuCode) + '」' : original.title) + '？';

  async function refresh(cause: Review['cause']) {
    setReview({ cause });
    setPending(true);
    try {
      const latest = await reload();
      void client.invalidateQueries({ queryKey: ['catalog', 'products'] });
      setReview({ cause, latest });
    } catch (error) {
      setReview({ cause, error });
    } finally {
      setPending(false);
    }
  }

  async function submit(base: Detail) {
    if (!allowed || pending || (review && locked)) return;
    const invalid: Errors = editing ? validateSpecs(specs) : {};
    if (kind === 'price' && !validPrice(price))
      invalid.priceMinor = price ? '請輸入 1 至 100,000,000 的整數金額。' : '請輸入新售價。';
    if (required || reason.trim()) {
      const parsed = reasonSchema.safeParse(reason);
      if (!parsed.success)
        invalid.reason =
          !required && Array.from(reason.trim()).length < 5
            ? '原因至少需要 5 個字元，或留空。'
            : parsed.error.issues[0]!.message;
    }
    setErrors(invalid);
    if (Object.keys(invalid).length) return;
    setPending(true);
    setFailure(undefined);
    try {
      const result = await saveAction(api, base, action, input, reason.trim());
      const queryKey = detailKey(original.productId);
      await client.cancelQueries({ queryKey });
      client.setQueryData(queryKey, result);
      void client.invalidateQueries({ queryKey: ['catalog', 'products'] });
      close(result.version === base.version ? '內容沒有變更。' : success(action, result, input));
    } catch (error) {
      if (!(error instanceof CatalogError)) {
        await refresh('network');
        return;
      }
      if (error.code === 'VERSION_CONFLICT') {
        await refresh('version');
        return;
      }
      if (error.status === 404 || error.code === 'INVALID_STATUS_TRANSITION') {
        const message =
          error.status === 404
            ? editing || kind === 'price'
              ? '找不到這個規格。'
              : '找不到這個商品或規格。'
            : editing
              ? '這個商品已封存，不能修改規格。'
              : kind === 'price'
                ? '這個商品已封存，不能改價。'
                : '商品狀態已改變，已重新載入。';
        close(message, true);
        void reload().catch(() => undefined);
        return;
      }
      setConfirmed(base);
      setFailure(error);
      setReview(undefined);
      const fields: Errors = {};
      if (error.code === 'SKU_CODE_EXISTS') fields['skus[0].skuCode'] = '這個貨號已被使用。';
      if (error.status === 400)
        for (const { field } of error.fields) {
          const name = field.match(/^attributes\[(\d+)\]\.name$/);
          fields[name ? 'name' + name[1] : editing ? 'skus[0].' + field : field] = '請檢查此欄位。';
        }
      setErrors(fields);
    } finally {
      setPending(false);
    }
  }

  // 恢復可售直接執行，StrictMode 重跑 effect 時不可重送。
  const activate = useEffectEvent(() => void submit(original));
  const started = useRef(false);
  useEffect(() => {
    if (kind === 'activate' && !started.current) {
      started.current = true;
      activate();
    }
  }, [kind]);

  function dismiss() {
    if (!pending && canLeave()) close();
  }
  function clear() {
    setErrors({});
    setFailure(undefined);
  }
  const processing = editing ? '儲存中…' : '處理中…';
  if (kind === 'activate' && !failure && !review)
    return (
      <Modal opened onClose={() => {}} withCloseButton={false} title="恢復可售">
        <Text role="status">處理中…</Text>
      </Modal>
    );
  return (
    <Modal
      opened
      onClose={dismiss}
      title={title}
      size="lg"
      withCloseButton={!pending && !review}
      closeOnClickOutside={!pending}
      closeOnEscape={!pending}
    >
      <form
        noValidate
        onSubmit={(e) => {
          e.preventDefault();
          if (!review) void submit(confirmed);
        }}
      >
        <Stack>
          {failure && (
            <ApiErrorAlert
              error={failure}
              message={
                failure.status === 400 &&
                kind === 'add' &&
                failure.fields.some((f) => f.field === 'skus')
                  ? '已達 100 個規格上限（含停售）。'
                  : failure.code === 'SKU_CODE_EXISTS'
                    ? ''
                    : messages[failure.code ?? '']
              }
            />
          )}
          {failure?.code === 'SKU_CODE_EXISTS' && (
            <Anchor
              component={Link}
              to={pages.products.path + '?' + new URLSearchParams({ skuCode: input.skuCode })}
            >
              查詢這個貨號
            </Anchor>
          )}
          {failure?.code === 'PRIMARY_IMAGE_REQUIRED' && editImages && (
            <Button onClick={editImages}>編輯圖片</Button>
          )}
          <fieldset
            disabled={pending || !allowed || !!review}
            style={{ border: 0, margin: 0, padding: 0, minWidth: 0 }}
          >
            <Stack>
              {editing && (
                <>
                  <SpecFields
                    title={original.title}
                    single={kind}
                    fixedNames={original.skus.length > (kind === 'edit' ? 1 : 0)}
                    specs={specs}
                    errors={errors}
                    change={(value) => {
                      setSpecs(value);
                      clear();
                    }}
                  />
                  {kind === 'edit' ? (
                    <Text>售價與狀態請用「改價」與「停售」。</Text>
                  ) : (
                    original.status === 'ACTIVE' &&
                    input.status === 'ACTIVE' && <Text>儲存後買家會立即看到這個規格。</Text>
                  )}
                </>
              )}
              {kind === 'price' && (
                <>
                  <Text>
                    規格：{sku.specName}（{sku.skuCode}）
                  </Text>
                  <Text>
                    目前售價：
                    {money(comparison?.current?.priceMinor ?? sku.priceMinor)}
                  </Text>
                  <TextInput
                    required
                    label="新售價（元）"
                    inputMode="numeric"
                    value={price}
                    error={errors.priceMinor}
                    onChange={(e) => {
                      setSpecs({
                        ...specs,
                        rows: [
                          {
                            ...specs.rows[0]!,
                            price: e.currentTarget.value,
                          },
                        ],
                      });
                      clear();
                    }}
                  />
                </>
              )}
              {kind === 'publish' && <Text>買家將可以搜尋與購買。</Text>}
              {kind === 'unpublish' && (
                <Text>買家立即看不到，也不能結帳。已成立的訂單不受影響，之後可以重新上架。</Text>
              )}
              {kind === 'deactivate' && <Text>買家將不能選擇這個規格。</Text>}
              {kind === 'archive' && (
                <Alert color="red">
                  封存後【無法恢復】，不能再上架，也不能修改內容、價格或規格。商品如果上架中，會立即從前台消失。已成立的訂單不受影響。只是暫時不賣時，請改用「下架」。
                </Alert>
              )}
              {(required || kind === 'price') && (
                <>
                  <ReasonField
                    label={required ? '原因' : '原因（選填）'}
                    required={required}
                    value={reason}
                    error={errors.reason}
                    onChange={(value) => {
                      setReason(value);
                      clear();
                    }}
                  />
                  <Text size="sm">請勿填寫個人資料、密碼或其他敏感資料。</Text>
                </>
              )}
              {kind === 'price' && (
                <Text>儲存後立即生效，只影響之後的結帳，已成立的訂單不變。</Text>
              )}
            </Stack>
          </fieldset>
          {review ? (
            <Alert
              color="orange"
              title={
                review.cause === 'version'
                  ? '商品已被更新'
                  : kind === 'price'
                    ? '無法確認是否已改價。'
                    : '無法確認是否已儲存。'
              }
            >
              <Stack>
                {review.cause === 'version' && (
                  <Text>
                    其他人剛修改了這個商品，你的變更還沒有儲存。請確認最新內容後再決定是否送出。
                  </Text>
                )}
                {!!review.error && (
                  <ApiErrorAlert
                    title="無法載入最新內容。"
                    error={review.error}
                    onRetry={() => void refresh(review.cause)}
                  />
                )}
                {comparison && (
                  <>
                    {comparison.description && <Text>{comparison.description}</Text>}
                    {matched || comparison.rows.length || comparison.applicable ? (
                      <Comparison rows={matched ? [] : comparison.rows} conflict={review.cause} />
                    ) : null}
                  </>
                )}
                <Group>
                  <Button
                    variant="default"
                    disabled={pending}
                    onClick={() => (review.latest ? close() : dismiss())}
                  >
                    {locked || !allowed ? '關閉' : '放棄我的變更'}
                  </Button>
                  {review.latest && !locked && allowed && (
                    <Button disabled={pending} onClick={() => void submit(review.latest!)}>
                      用我的內容再送一次
                    </Button>
                  )}
                  {pending && <Text>{processing}</Text>}
                </Group>
              </Stack>
            </Alert>
          ) : (
            <Group justify="end">
              <Button disabled={pending} variant="default" onClick={dismiss}>
                取消
              </Button>
              {allowed && (
                <Button
                  color={kind === 'archive' ? 'red' : undefined}
                  disabled={pending}
                  type="submit"
                >
                  {pending
                    ? processing
                    : kind === 'edit'
                      ? '儲存'
                      : kind === 'add'
                        ? label
                        : '確認' + label}
                </Button>
              )}
            </Group>
          )}
        </Stack>
      </form>
    </Modal>
  );
}
