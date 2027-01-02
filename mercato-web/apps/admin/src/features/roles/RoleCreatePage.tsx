import { zodResolver } from '@hookform/resolvers/zod';
import {
  Anchor,
  Button,
  Checkbox,
  Group,
  Skeleton,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Controller, useForm } from 'react-hook-form';
import { Link, useNavigate } from 'react-router';
import { z } from 'zod';

import { pages } from '../../app/pages';
import { ApiErrorAlert, LoadErrorAlert } from '../../shared/ApiErrorAlert';
import { ApiError, errorMessage } from '../../shared/apiError';
import { reasonSchema } from '../../shared/reason';
import { ReasonField } from '../../shared/ReasonField';
import { isDenied, useCreateRole, usePermissions, type RoleApiError } from './api';

const FORBIDDEN_CODES = ['ADMIN', 'OPERATOR', 'SYSTEM', 'NONE', 'KEYCLOAK_ADMIN'];
const CODE_MESSAGE = '角色代碼格式不符，或是不可使用的名稱。';

const formSchema = z.object({
  roleCode: z.string().superRefine((value, context) => {
    const message = !value
      ? '請填寫這個欄位。'
      : !/^[A-Z][A-Z0-9_]{2,63}$/.test(value) || FORBIDDEN_CODES.includes(value)
        ? CODE_MESSAGE
        : undefined;
    if (message) {
      context.addIssue({ code: 'custom', message });
    }
  }),
  displayName: z
    .string()
    .transform((value) => value.trim())
    .superRefine((value, context) => {
      const message = !value
        ? '請填寫這個欄位。'
        : /\p{Cc}/u.test(value)
          ? '角色名稱不可包含控制字元。'
          : Array.from(value).length > 128
            ? '角色名稱不可超過 128 個字元。'
            : undefined;
      if (message) {
        context.addIssue({ code: 'custom', message });
      }
    }),
  permissionCodes: z.array(z.string()).min(1, '請至少選一個權限點。'),
  reason: reasonSchema,
});

const fieldMessages = {
  roleCode: CODE_MESSAGE,
  displayName: '角色名稱格式不符。',
  permissionCodes: '權限點內容有誤，請重新選擇。',
  reason: '原因格式不符。',
};

export function RoleCreatePage() {
  const navigate = useNavigate();
  const permissions = usePermissions();
  const mutation = useCreateRole();
  const permissionList = isDenied(permissions.error) ? undefined : permissions.data;
  const { control, handleSubmit, setError, setValue, getValues } = useForm({
    resolver: zodResolver(formSchema),
    mode: 'onTouched',
    defaultValues: {
      roleCode: '',
      displayName: '',
      permissionCodes: [] as string[],
      reason: '',
    },
  });
  const pending = mutation.isPending;
  const unavailable = !permissionList?.length;

  async function dropReserved() {
    const { data } = await permissions.refetch();
    const reserved = data?.filter((item) => item.reserved).map((item) => item.permissionCode);
    setValue(
      'permissionCodes',
      getValues('permissionCodes').filter((code) => !reserved?.includes(code)),
    );
  }

  const submit = handleSubmit((values) => {
    mutation.mutate(
      values,
      {
        onSuccess: (role) =>
          void navigate(`${pages.roles.path}?role=${encodeURIComponent(role.roleId)}`, {
            state: { notice: '角色已建立。' },
          }),
        onError: (error) => {
          const { code, fields = [] } = error as Partial<RoleApiError>;
          if (code === 'ROLE_CODE_EXISTS') {
            setError('roleCode', { message: '這個角色代碼已被使用。' }, { shouldFocus: true });
          }
          if (code === 'RESERVED_PERMISSION') {
            void dropReserved();
          }
          if (code === 'INVALID_REQUEST') {
            for (const [name, message] of Object.entries(fieldMessages)) {
              if (fields.some((field) => field === name || field.startsWith(`${name}[`))) {
                setError(name as keyof typeof fieldMessages, { message });
              }
            }
          }
        },
      },
    );
  });

  const error = mutation.error as Partial<RoleApiError> | null;
  const formMessage =
    !mutation.isError || error?.code === 'ROLE_CODE_EXISTS'
      ? undefined
      : error?.code === 'RESERVED_PERMISSION'
        ? '保留權限只能屬於 SUPER_ADMIN。'
        : mutation.error instanceof ApiError
          ? errorMessage(mutation.error)
          : '連線中斷，無法確認角色是否已建立。請先回角色清單查看。';

  return (
    <Stack maw={720}>
      <Anchor component={Link} to={pages.roles.path}>
        返回{pages.roles.title}
      </Anchor>
      <Title order={2}>{pages.roleCreate.title}</Title>
      <form
        noValidate
        onSubmit={(event) => {
          event.preventDefault();
          if (!pending && !unavailable && !permissions.isFetching) {
            void submit();
          }
        }}
      >
        <Stack>
          <Controller
            name="roleCode"
            control={control}
            render={({ field, fieldState, formState }) => (
              <TextInput
                label="角色代碼"
                description="大寫英文字母開頭，可用數字與 _，3 至 64 字元"
                required
                readOnly={pending}
                {...field}
                error={(fieldState.isDirty || formState.isSubmitted) && fieldState.error?.message}
              />
            )}
          />
          <Controller
            name="displayName"
            control={control}
            render={({ field, fieldState, formState }) => (
              <TextInput
                label="角色名稱"
                required
                readOnly={pending}
                {...field}
                error={(fieldState.isDirty || formState.isSubmitted) && fieldState.error?.message}
              />
            )}
          />
          <Text size="sm">授權範圍：全平台（PLATFORM），僅限內部人員</Text>

          {permissions.isPending && (
            <Stack gap="xs" role="status" aria-label="載入中">
              <Skeleton height={24} />
              <Skeleton height={24} />
              <Skeleton height={24} />
            </Stack>
          )}
          {(permissions.isError || permissionList?.length === 0) && (
            <LoadErrorAlert
              title="無法載入權限清單。"
              error={permissions.error}
              retrying={permissions.isFetching}
              onRetry={() => void permissions.refetch()}
            />
          )}
          {!unavailable && (
            <Controller
              name="permissionCodes"
              control={control}
              render={({ field, fieldState }) => (
                <Checkbox.Group
                  label="權限點（至少選一個）"
                  required
                  value={field.value}
                  onChange={field.onChange}
                  error={fieldState.error?.message}
                >
                  <Stack gap="xs" my="xs">
                    {permissionList.map(({ permissionCode, description, reserved }) => (
                      <Checkbox
                        key={permissionCode}
                        value={permissionCode}
                        label={permissionCode}
                        description={
                          reserved
                            ? `${description}（保留，僅 SUPER_ADMIN）`
                            : permissionCode.includes(':own:')
                              ? `${description}（僅買家）`
                              : description
                        }
                        disabled={reserved || permissionCode.includes(':own:') || pending}
                      />
                    ))}
                  </Stack>
                </Checkbox.Group>
              )}
            />
          )}

          <Controller
            name="reason"
            control={control}
            render={({ field, fieldState, formState }) => (
              <ReasonField
                {...field}
                readOnly={pending}
                error={(fieldState.isDirty || formState.isSubmitted) && fieldState.error?.message}
              />
            )}
          />
          <Text size="sm">建立後，角色代碼與名稱無法修改，角色也無法刪除。</Text>
          {formMessage && <ApiErrorAlert error={mutation.error} message={formMessage} />}
          <Group justify="flex-end">
            <Button
              variant="default"
              disabled={pending}
              onClick={() => void navigate(pages.roles.path)}
            >
              取消
            </Button>
            <Button type="submit" disabled={pending || unavailable || permissions.isFetching}>
              {pending ? '處理中…' : '建立角色'}
            </Button>
          </Group>
        </Stack>
      </form>
    </Stack>
  );
}
