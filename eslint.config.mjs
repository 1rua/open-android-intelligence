import * as parser from 'eslint-parser-oxc';
import { createNodeResolver, importX } from 'eslint-plugin-import-x';

const sourceExtensions = ['js', 'mjs', 'cjs', 'jsx', 'ts', 'mts', 'cts', 'tsx'];
const scriptFiles = [`**/*.{${sourceExtensions.join(',')}}`];
const importExtensions = sourceExtensions.map(extension => `.${extension}`);
const excludedSources = [
  'apps/android/conversation-ui/src/main/assets/katex',
  'integrations/oai-android-mcp/test/fixtures/dsh-remote',
  'tools/remote/fixtures',
  'tools/remote-interop/fixtures',
  'tools/remote-interop/harness-fixtures',
  'tools/remote-interop/release-fixtures',
  'tools/remote-server/fixtures',
];

// 这些占位值本身没有提供失败原因，保留带错误信息的返回和有副作用的调用。
const silentValue = [
  'Identifier[name="undefined"]',
  'Literal[raw=/^(?:null|false|0|""|\'\')$/]',
  'TemplateLiteral[quasis.0.value.raw=""][expressions.length=0]',
  'UnaryExpression[operator="void"][argument.type="Literal"]',
  'ArrayExpression[elements.length=0]',
  'ObjectExpression[properties.length=0]',
].join(', ');

function silentBlock(block) {
  const singleStatement = `${block}[body.length=1]`;
  return [
    `${block}[body.length=0]`,
    `${singleStatement} > :matches(EmptyStatement, ContinueStatement, BreakStatement)`,
    `${singleStatement} > ReturnStatement[argument=null]`,
    `${singleStatement} > ReturnStatement > :matches(${silentValue})`,
  ].join(', ');
}

const catchCallback = [
  'CallExpression[callee.type="MemberExpression"][arguments.length=1]',
  ':matches([callee.computed=false][callee.property.name="catch"], ',
  '[callee.computed=true][callee.property.value="catch"])',
  ' > :matches(ArrowFunctionExpression, FunctionExpression)',
].join('');

// 只在调用方提供同一版本的源码目录时启用跨文件检查。
const cycleConfig = {
  files: scriptFiles,
  plugins: { 'import-x': importX },
  settings: {
    'import-x/extensions': importExtensions,
    'import-x/ignore': excludedSources.map(directory =>
      `(?:^|[/\\\\])${directory.split('/').map(segment => RegExp.escape(segment)).join('[/\\\\]')}[/\\\\]`,
    ),
    'import-x/resolver-next': [createNodeResolver({
      extensions: [...importExtensions, '.json', '.node'],
      extensionAlias: {
        '.js': ['.js', '.ts', '.tsx'],
        '.mjs': ['.mjs', '.mts'],
        '.cjs': ['.cjs', '.cts'],
      },
    })],
  },
  rules: {
    'import-x/no-cycle': ['error', { ignoreExternal: true }],
    'import-x/no-self-import': 'error',
  },
};

export default [
  {
    ignores: [
      '.worktrees/**',
      '.toolchains/**',
      'third_party/**',
      '**/{build,dist,target,coverage,.gradle}/**',
      ...excludedSources.map(directory => `${directory}/**`),
    ],
  },
  {
    files: scriptFiles,
    linterOptions: { noInlineConfig: true },
    // 解析器按文件扩展名识别 TS 和 JSX，不加载 TypeScript 编译器 API。
    languageOptions: { parser },
    rules: {
      complexity: ['error', 10],
      'max-lines-per-function': ['error', {
        max: 50,
        skipBlankLines: false,
        skipComments: false,
        IIFEs: true,
      }],
      'max-depth': ['error', 4],
      'no-unused-vars': ['error', {
        args: 'none',
        caughtErrors: 'none',
        ignoreRestSiblings: true,
      }],
      camelcase: ['error', {
        properties: 'never',
        ignoreDestructuring: true,
        ignoreImports: true,
      }],
      'no-restricted-syntax': ['error',
        {
          selector: ':matches(TSTypeAliasDeclaration, TSInterfaceDeclaration, TSEnumDeclaration) > Identifier.id[name=/[a-z].*_[A-Za-z0-9]|[A-Za-z0-9]_.*[a-z]/]',
          message: '类型、接口和枚举名称请使用驼峰写法。',
        },
        {
          selector: silentBlock('CatchClause > BlockStatement'),
          message: '捕获异常后须抛出、记录或返回明确的失败结果。',
        },
        {
          selector: [
            silentBlock(`${catchCallback} > BlockStatement`),
            `${catchCallback} > :matches(${silentValue})`,
          ].join(', '),
          message: 'Promise 的 catch 回调须抛出、记录或返回明确的失败结果。',
        },
      ],
    },
  },
  ...(process.env.OAI_ESLINT_CHECK_CYCLES === '1' ? [cycleConfig] : []),
];
