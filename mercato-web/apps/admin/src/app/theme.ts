import { createTheme } from '@mantine/core';

const fontFamily =
  '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang TC", "Noto Sans TC", "Microsoft JhengHei", sans-serif';

/** 繁體中文主題：中文字型後備鏈；中文行高需比拉丁文字寬。 */
export const theme = createTheme({
  fontFamily,
  headings: { fontFamily },
  lineHeights: { md: '1.7' },
});
