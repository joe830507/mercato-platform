import { Button, Group, NativeSelect, TextInput } from '@mantine/core';
import { useRef, useState, type FormEvent } from 'react';

import type { AccountStatus, RealmType } from './api';
import { statusLabels } from './format';

const EMAIL_MAX_LENGTH = 256;

const statusOptions: Record<RealmType, AccountStatus[]> = {
  STAFF: ['ACTIVE', 'DISABLED'],
  BUYER: ['ACTIVE', 'SUSPENDED'],
};

function emailError(value: string): string | undefined {
  return Array.from(value.trim()).length > EMAIL_MAX_LENGTH
    ? `Email 不可超過 ${EMAIL_MAX_LENGTH} 個字元。`
    : undefined;
}

export interface SearchValues {
  email?: string;
  status?: AccountStatus;
}

export function AccountSearchForm({
  realmType,
  initialEmail = '',
  loading,
  serverEmailError,
  onSearch,
}: {
  realmType: RealmType;
  initialEmail?: string;
  loading: boolean;
  serverEmailError?: string;
  onSearch: (values: SearchValues) => void;
}) {
  // Email 只留在記憶體，不寫入網址列（UI Spec 2.3）。
  const [email, setEmail] = useState(initialEmail);
  const [status, setStatus] = useState('');
  const [showError, setShowError] = useState(false);
  const emailRef = useRef<HTMLInputElement>(null);
  const error = emailError(email);

  function submit(event: FormEvent) {
    event.preventDefault();
    if (error) {
      setShowError(true);
      emailRef.current?.focus();
      return;
    }
    onSearch({
      email: email.trim() || undefined,
      status: statusOptions[realmType].find((option) => option === status),
    });
  }

  return (
    // 欄位刻意不設 `name`：即使表單被原生送出，Email 也不會出現在網址上。
    <form noValidate onSubmit={submit}>
      <Group align="flex-start">
        <TextInput
          ref={emailRef}
          label="完整 Email 搜尋"
          type="email"
          autoComplete="off"
          w={320}
          value={email}
          readOnly={loading}
          error={(showError && error) || serverEmailError}
          onChange={(event) => setEmail(event.currentTarget.value)}
          onBlur={() => setShowError(true)}
        />
        <NativeSelect
          label="狀態"
          value={status}
          data={[
            { value: '', label: '全部' },
            ...statusOptions[realmType].map((value) => ({ value, label: statusLabels[value] })),
          ]}
          onChange={(event) => setStatus(event.currentTarget.value)}
        />
        <Button type="submit" mt={25} disabled={loading}>
          {loading ? '處理中…' : '搜尋'}
        </Button>
      </Group>
    </form>
  );
}
