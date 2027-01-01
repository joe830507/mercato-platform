import {
  Button,
  Checkbox,
  Group,
  NativeSelect,
  Radio,
  Stack,
  Text,
  Textarea,
  TextInput,
  Title,
} from '@mantine/core';
import type { Basics } from './api';
import { ProductImage } from './ProductImage';
import {
  categoryOptions,
  lengthOf,
  validUrl,
  type Errors,
  type Row,
  type Specs,
} from './productForm';

function replace<T>(items: T[], i: number, value: T) {
  return items.map((item, j) => (i === j ? value : item));
}
function remove<T>(items: T[], i: number) {
  return items.filter((_, j) => i !== j);
}

export function ProductFields({
  data,
  change,
  options,
  current,
  archived,
  errors,
  loading,
}: {
  data: Basics;
  change: (value: Basics) => void;
  options: ReturnType<typeof categoryOptions>;
  current?: string;
  archived: boolean;
  errors: Errors;
  loading: boolean;
}) {
  const { images, title } = data;
  function move(i: number, j: number) {
    const next = [...images];
    next.splice(j, 0, ...next.splice(i, 1));
    change({ ...data, images: next });
  }
  function fields(key: 'title' | 'description' | 'brand', label: string, max: string) {
    const value = data[key] ?? '';
    return {
      name: key,
      label,
      description: lengthOf(value) + ' / ' + max,
      value,
      error: errors[key],
      onChange: (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement>) =>
        change({
          ...data,
          [key]: key === 'brand' ? e.currentTarget.value || null : e.currentTarget.value,
        }),
    };
  }
  return (
    <>
      {!archived && (
        <>
          <TextInput {...fields('title', '名稱', '200')} withAsterisk />
          <TextInput {...fields('brand', '品牌', '100')} />
        </>
      )}
      <NativeSelect
        name="categoryId"
        label="分類"
        withAsterisk
        disabled={loading}
        error={errors.categoryId}
        value={data.categoryId}
        onChange={(e) => change({ ...data, categoryId: e.currentTarget.value })}
      >
        <option value="">{loading ? '載入中…' : '請選擇分類'}</option>
        {options.map(({ id, label, leaf }) => (
          <option key={id} value={id} disabled={!leaf && id !== current}>
            {label}
            {!leaf && id === current ? '（目前的分類）' : ''}
          </option>
        ))}
      </NativeSelect>
      {!archived && (
        <>
          <Textarea {...fields('description', '描述', '10,000')} minRows={4} autosize />
          <Title order={4}>圖片（最多 10 張，依順序顯示）</Title>
          {errors.images && <Text c="red">{errors.images}</Text>}
          {images.map(({ primary, url }, i) => (
            <Group key={i} align="center">
              <Radio
                label="主圖"
                name="primary"
                checked={primary}
                onChange={() =>
                  change({
                    ...data,
                    images: images.map((img, j) => ({
                      ...img,
                      primary: i === j,
                    })),
                  })
                }
              />
              <TextInput
                flex={1}
                miw={180}
                label={'圖片網址 ' + (i + 1)}
                value={url}
                name={'images[' + i + '].url'}
                error={errors['images[' + i + '].url']}
                onChange={(e) =>
                  change({
                    ...data,
                    images: replace(images, i, {
                      primary,
                      url: e.currentTarget.value,
                    }),
                  })
                }
              />
              <ProductImage key={url} alt={title} url={validUrl(url) ? url.trim() : null} />
              <Button variant="default" disabled={i === 0} onClick={() => move(i, i - 1)}>
                上移
              </Button>
              <Button
                variant="default"
                disabled={i === images.length - 1}
                onClick={() => move(i, i + 1)}
              >
                下移
              </Button>
              <Button
                variant="subtle"
                color="red"
                onClick={() => {
                  const rest = remove(images, i);
                  change({
                    ...data,
                    images: primary ? rest.map((img, j) => ({ ...img, primary: j === 0 })) : rest,
                  });
                }}
              >
                移除
              </Button>
            </Group>
          ))}
          <Button
            variant="light"
            disabled={images.length >= 10}
            onClick={() =>
              change({
                ...data,
                images: [...images, { url: '', primary: !images.length }],
              })
            }
          >
            新增圖片
          </Button>
        </>
      )}
    </>
  );
}

export function SpecFields({
  specs,
  change,
  errors,
  title,
  single,
  fixedNames,
}: {
  single?: 'add' | 'edit';
  fixedNames?: boolean;
  specs: Specs;
  change: (specs: Specs) => void;
  errors: Errors;
  title: string;
}) {
  const { names, rows } = specs;
  return (
    <Stack>
      {!single && <Title order={4}>規格（最多 100 個）</Title>}
      {fixedNames ? (
        <Text>要改變屬性種類，請另建商品。</Text>
      ) : (
        <Group align="end">
          {names.map((name, i) => (
            <Group key={i} gap="xs" align="end">
              <TextInput
                label={'屬性名稱 ' + (i + 1)}
                name={'name' + i}
                value={name}
                error={errors['name' + i]}
                onChange={(e) =>
                  change({
                    ...specs,
                    names: replace(names, i, e.currentTarget.value),
                  })
                }
              />
              <Button
                variant="subtle"
                disabled={names.length === 1 && rows.length > 1}
                onClick={() =>
                  change({
                    names: remove(names, i),
                    rows: rows.map((row) => ({
                      ...row,
                      values: remove(row.values, i),
                    })),
                  })
                }
              >
                移除屬性
              </Button>
            </Group>
          ))}
          <Button
            variant="light"
            disabled={names.length >= 5}
            onClick={() =>
              change({
                names: [...names, ''],
                rows: rows.map((row) => ({ ...row, values: [...row.values, ''] })),
              })
            }
          >
            新增屬性
          </Button>
        </Group>
      )}
      {names.length > 0 && !rows.length && (
        <Text c="dimmed" size="sm">
          沒有規格時不會儲存屬性名稱。請先新增規格或移除屬性。
        </Text>
      )}
      {errors.skus && <Text c="red">{errors.skus}</Text>}
      {rows.map((row, i) => {
        const key = 'skus[' + i + ']';
        const update = (patch: Partial<Row>) =>
          change({ ...specs, rows: replace(rows, i, { ...row, ...patch }) });
        return (
          <Stack key={i} gap="xs">
            <Group align="end" gap="xs">
              <TextInput
                flex={1}
                miw={130}
                label="貨號"
                withAsterisk
                name={key + '.skuCode'}
                value={row.skuCode}
                error={errors[key + '.skuCode'] || errors[key]}
                onChange={(e) => update({ skuCode: e.currentTarget.value })}
              />
              {row.values.map((value, j) => {
                const path = key + '.attributes[' + j + '].value';
                return (
                  <TextInput
                    key={j}
                    flex={1}
                    miw={100}
                    label={names[j] || '屬性值 ' + (j + 1)}
                    withAsterisk
                    name={path}
                    value={value}
                    error={errors[path]}
                    onChange={(e) =>
                      update({
                        values: replace(row.values, j, e.currentTarget.value),
                      })
                    }
                  />
                );
              })}
              {single !== 'edit' && (
                <TextInput
                  flex={1}
                  miw={130}
                  label="售價（元）"
                  withAsterisk
                  inputMode="numeric"
                  name={key + '.priceMinor'}
                  value={row.price}
                  error={errors[key + '.priceMinor']}
                  onChange={(e) => update({ price: e.currentTarget.value })}
                />
              )}
              <TextInput
                flex={1}
                miw={150}
                label="規格圖網址"
                name={key + '.imageUrl'}
                value={row.imageUrl}
                error={errors[key + '.imageUrl']}
                onChange={(e) => update({ imageUrl: e.currentTarget.value })}
              />
              {row.imageUrl && (
                <ProductImage
                  key={row.imageUrl}
                  url={validUrl(row.imageUrl) ? row.imageUrl.trim() : null}
                  alt={[title, ...row.values].join(' / ')}
                />
              )}
              {single !== 'edit' && (
                <Checkbox
                  label={single ? '立即可售' : '可售'}
                  checked={row.status === 'ACTIVE'}
                  onChange={(e) =>
                    update({
                      status: e.currentTarget.checked ? 'ACTIVE' : 'INACTIVE',
                    })
                  }
                />
              )}
              {!single && (
                <Button
                  variant="subtle"
                  color="red"
                  onClick={() => change({ ...specs, rows: remove(rows, i) })}
                >
                  移除
                </Button>
              )}
            </Group>
          </Stack>
        );
      })}
      {!single && (
        <Button
          variant="light"
          disabled={rows.length >= 100 || (!names.length && !!rows.length)}
          onClick={() =>
            change({
              ...specs,
              rows: [
                ...rows,
                {
                  skuCode: '',
                  price: '',
                  imageUrl: '',
                  status: 'ACTIVE',
                  values: names.map(() => ''),
                },
              ],
            })
          }
        >
          新增規格
        </Button>
      )}
    </Stack>
  );
}
