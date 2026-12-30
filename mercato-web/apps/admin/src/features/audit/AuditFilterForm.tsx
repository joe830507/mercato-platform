import { Button, Group, NativeSelect, Stack, TextInput } from '@mantine/core';
import { useRef, useState, type FormEvent } from 'react';

import type { AuditFilter } from './api';
import { outcomeLabels } from './format';

const textFields = [
  { name: 'actorId', label: '操作者 ID', max: 128 },
  { name: 'resourceType', label: '資源類型', max: 64 },
  { name: 'resourceId', label: '資源 ID', max: 128 },
] as const;

const timeFields = [
  { name: 'from', label: '起始時間（含）' },
  { name: 'to', label: '結束時間（不含）' },
] as const;

type FieldName = (typeof textFields)[number]['name'] | (typeof timeFields)[number]['name'];
type Values = Record<FieldName | 'outcome', string>;
type Errors = Partial<Record<FieldName, string>>;

const empty: Values = {
  actorId: '',
  resourceType: '',
  resourceId: '',
  outcome: '',
  from: '',
  to: '',
};

/** `datetime-local` 是本地時間；送出時轉為含時區的 ISO 8601。 */
function toInstant(value: string): string | undefined {
  const date = new Date(value);
  return value && !Number.isNaN(date.getTime()) ? date.toISOString() : undefined;
}

/** `badInput`：日期時間只填了一部分，這時 `value` 是空字串，不可當成沒填。 */
function validate(values: Values, badInput: (name: FieldName) => boolean): Errors {
  const errors: Errors = {};
  for (const { name, max } of textFields) {
    // 與後端相同，以 `length` 計算。
    if (values[name].trim().length > max) {
      errors[name] = `不可超過 ${max} 個字元。`;
    }
  }
  for (const { name } of timeFields) {
    if (badInput(name) || (values[name] && !toInstant(values[name]))) {
      errors[name] = '請輸入完整的日期與時間。';
    }
  }
  const from = toInstant(values.from);
  const to = toInstant(values.to);
  if (from && to && to <= from) {
    errors.to = '結束時間要晚於起始時間。';
  }
  return errors;
}

export function AuditFilterForm({
  loading,
  serverFields,
  onSearch,
  onClear,
}: {
  loading: boolean;
  /** 後端 `400` 指出的欄位。 */
  serverFields: string[];
  onSearch: (filter: AuditFilter) => void;
  onClear: () => void;
}) {
  // 條件只留在記憶體，不寫入網址列。
  const [values, setValues] = useState(empty);
  const [errors, setErrors] = useState<Errors>({});
  const inputs = useRef<Partial<Record<FieldName, HTMLInputElement | null>>>({});
  const badInput = (name: FieldName) => inputs.current[name]?.validity.badInput ?? false;

  function change(name: keyof Values, value: string) {
    const next = { ...values, [name]: value };
    setValues(next);
    // 已顯示的錯誤在符合規則後立即消失（UI Spec 2.1）。
    const current = validate(next, badInput);
    setErrors((shown) =>
      Object.fromEntries(
        Object.keys(shown).flatMap((key) => {
          const message = current[key as FieldName];
          return message ? [[key, message]] : [];
        }),
      ),
    );
  }

  function blur(name: FieldName) {
    const message = validate(values, badInput)[name];
    setErrors((shown) => ({ ...shown, [name]: message }));
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    const found = validate(values, badInput);
    setErrors(found);
    const first = [...textFields, ...timeFields].find(({ name }) => found[name]);
    if (first) {
      inputs.current[first.name]?.focus();
      return;
    }
    onSearch({
      actorId: values.actorId.trim() || undefined,
      resourceType: values.resourceType.trim() || undefined,
      resourceId: values.resourceId.trim() || undefined,
      outcome: (['SUCCESS', 'DENIED', 'FAILED'] as const).find((item) => item === values.outcome),
      from: toInstant(values.from),
      to: toInstant(values.to),
    });
  }

  function clear() {
    // 只填一部分的日期時間，重設 state 清不掉畫面上的內容。
    for (const { name } of timeFields) {
      const input = inputs.current[name];
      if (input) {
        input.value = '';
      }
    }
    setValues(empty);
    setErrors({});
    onClear();
  }

  function fieldProps(name: FieldName) {
    return {
      ref: (element: HTMLInputElement | null) => {
        inputs.current[name] = element;
      },
      value: values[name],
      readOnly: loading,
      error: errors[name] ?? (serverFields.includes(name) ? '格式或長度不符。' : undefined),
      onChange: (event: FormEvent<HTMLInputElement>) => change(name, event.currentTarget.value),
      onBlur: () => blur(name),
    };
  }

  return (
    // 欄位刻意不設 `name`：即使表單被原生送出，條件也不會出現在網址上。
    <form noValidate onSubmit={submit}>
      <Stack gap="xs">
        <Group align="flex-start">
          {textFields.map(({ name, label }) => (
            <TextInput key={name} label={label} autoComplete="off" w={320} {...fieldProps(name)} />
          ))}
        </Group>
        <Group align="flex-start">
          <NativeSelect
            label="結果"
            value={values.outcome}
            data={[
              { value: '', label: '全部' },
              ...Object.entries(outcomeLabels).map(([value, label]) => ({ value, label })),
            ]}
            onChange={(event) => change('outcome', event.currentTarget.value)}
          />
          {timeFields.map(({ name, label }) => (
            <TextInput
              key={name}
              type="datetime-local"
              step={1}
              label={label}
              {...fieldProps(name)}
            />
          ))}
        </Group>
        <Group justify="flex-end">
          <Button variant="default" disabled={loading} onClick={clear}>
            清除條件
          </Button>
          <Button type="submit" disabled={loading}>
            {loading ? '處理中…' : '查詢'}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
