# Java SQL Migration Kit · 사용자 가이드

[제품 소개](../README.md) · [JAR 다운로드](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest) · [명령 복사](#상황별-명령-복사하기) · [오류 해결](#10-오류-해결)

## 폴더 전체를 Oracle에서 PostgreSQL로 바꾸기

[설치](#설치-및-무결성-확인) 후 `jsm.jar`가 있는 폴더에서 실행하세요. `project`만 실제 폴더 경로로 바꾸면 됩니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -A
```

> [!IMPORTANT]
> `-A`는 검증된 변경을 **원본에 직접 적용**합니다. 미리 보려면 마지막 `-A`를 빼세요.

## 기능별 바로가기

| 하려는 일 | 바로가기 |
| --- | --- |
| 처음 실행하기 | [Windows·Linux 설치](#설치-및-무결성-확인) · [파일 하나](#sql-파일-하나만-바꾸기) · [여러 경로](#여러-폴더와-파일-지정하기) |
| 변환 범위 정하기 | [지원 DB](#2-지원-db-및-의미-계약) · [파일 선택](#3-파일-및-프로젝트-분석) · [폴더 제외와 인코딩](#상황별-명령-복사하기) |
| 옵션 찾기 | [명령어](#4-cli-명령) · [단축어](#명령어와-옵션-단축어) · [기본값](#변환-옵션과-기본값) · [YAML 설정](#설정-파일로-반복-실행하기) |
| 결과 확인하기 | [보고서 읽기](#8-보고서-판정-및-종료코드) · [종료코드](#종료코드) · [오류 해결](#10-오류-해결) |
| 원본 관리하기 | [미리보기](#원본을-유지하고-미리보기) · [계획 적용](#9-적용-및-복구) · [복구](#원본으로-되돌리기) |

**개발자 참고** · [Java API](#6-java-api) · [스키마 매핑](#스키마테이블컬럼-매핑) · [함수 매핑](#사용자-정의-함수-매핑) · [SQL 변환 규칙](#sql-변환-규칙) · [보안](#파일과-데이터-보호) · [빌드](#12-빌드-및-배포)

## 1. 실행 환경 및 기본 사용

Java 8 이상, Windows/Linux/macOS에서 독립 실행형 JAR를 사용합니다. 정적 분석에는 DB, Git, Java 프로젝트의 빌드, 프레임워크, 인터넷 연결이 필요하지 않습니다. 기본 인코딩은 UTF-8입니다.

### 설치 및 무결성 확인

[GitHub Releases](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest)에서 실행 JAR와 `SHA256SUMS.txt`를 새 폴더에 받습니다. 자동 생성된 소스 압축 파일은 실행에 필요하지 않습니다. 파일 이름을 바꾸기 전에 체크섬을 확인하세요.

아래 예시는 0.1.0 기준입니다.

<details>
<summary>Windows PowerShell에서 확인하고 설치하기</summary>

```powershell
$jar = 'java-sql-migration-kit-0.1.0.jar'
$hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $jar).Hash.ToLowerInvariant()
if ((Get-Content -Raw -LiteralPath SHA256SUMS.txt).Trim() -cne "$hash  $jar") { throw 'SHA-256 mismatch' }
Copy-Item -LiteralPath $jar -Destination jsm.jar
```

</details>

<details>
<summary>Linux 터미널에서 확인하고 설치하기</summary>

```bash
sha256sum -c SHA256SUMS.txt && cp java-sql-migration-kit-0.1.0.jar jsm.jar
```

</details>

체크섬이 일치하지 않으면 실행을 중단하고 같은 릴리즈에서 두 파일을 다시 받습니다. 버전을 바꿀 때는 새 폴더를 사용하고 기존 계획과 백업을 보관하세요. 이전 버전으로 생성한 계획은 해당 버전으로 처리하거나 새 버전에서 다시 생성합니다.

### 작업에 맞는 명령 선택

Windows PowerShell과 Linux 터미널에서 **필요한 한 줄만** 실행하세요. 공백이 있는 경로는 따옴표로 감싸세요.

[폴더 전체](#폴더-전체를-oracle에서-postgresql로-바꾸기) · [파일 하나](#sql-파일-하나만-바꾸기) · [여러 경로](#여러-폴더와-파일-지정하기) · [미리보기](#원본을-유지하고-미리보기)

### SQL 파일 하나만 바꾸기

`orders.sql`만 수정합니다. 같은 폴더의 다른 파일은 읽거나 변경하지 않습니다.

```shell
java -jar jsm.jar c -s "project/orders.sql" -f oracle -t postgresql -A
```

### 여러 폴더와 파일 지정하기

경로마다 `-s`를 붙입니다. 아래 명령은 `src` 하위 전체와 `common/orders.sql` 한 파일을 함께 분석합니다.

```shell
java -jar jsm.jar c -s "src" -s "common/orders.sql" -f oracle -t postgresql -A
```

| 바꿀 항목 | 사용법 |
| --- | --- |
| 경로 `-s` | Windows에서는 `-s "D:/업무 프로젝트/sql"`, Linux에서는 `-s "/home/me/project/sql"` |
| 원본 DB `-f`와 대상 DB `-t` | `oracle`, `postgresql`, `mysql`, `mariadb`, `sqlserver`, `tibero` 중 서로 다른 두 DB 선택 |
| 원본 적용 `-A` | 생략하면 미리보기. 검토할 SQL이 있으면 기본적으로 전체 적용 보류 |

### 원본을 유지하고 미리보기

아래 명령은 변경 계획과 보고서만 만듭니다. `.jsm/migration`은 새 폴더여야 합니다. 매번 새 경로를 자동으로 받으려면 `-o .jsm/migration`을 빼세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -o .jsm/migration
```

검토 후 원본에 반영하려면 [저장한 계획 적용](#9-적용-및-복구)을 참고하세요.

### 실행 결과 확인

**마지막 상태가 `APPLIED`이면 원본에 반영됐습니다.** 진행률 100%는 해당 단계가 끝났다는 뜻입니다.

| 확인할 내용 | 확인 위치 |
| --- | --- |
| 변경된 줄 | 작업 저장소에서 `git diff` |
| 분석 결과 | `.jsm/runs/<실행 ID>/report.html` 또는 같은 폴더의 `report.xlsx`, `report.json` |
| 계획과 실제 적용 내역 | `plan.json`과 `application-*.json` |

원본 교체는 Windows 로컬 NTFS와 안전한 원자적 교체를 지원하는 Linux 경로에서 가능합니다. `ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE`이면 적용 상태와 복구 기록을 확인하세요.

[보고서에서 검토 항목 찾기](#우선순위와-변경-검토) · [오류 해결](#10-오류-해결) · [적용 및 복구](#9-적용-및-복구)

### 실행 확인이 필요할 때

| 확인할 내용 | 실행할 명령 |
| --- | --- |
| Java 버전 | `java -version` |
| JSM 버전 | `java -jar jsm.jar --version` |
| 전체 명령 | `java -jar jsm.jar -h` |
| 변환 옵션 | `java -jar jsm.jar c -h` |
| 작업 경로와 환경 | `java -jar jsm.jar doctor --source "project"` |

### 분석과 버전 지정 예제

원본 SQL의 위험 요소만 분석하려면 아래 명령을 실행하세요.

```shell
java -jar jsm.jar analyze --source "project" --from oracle --to postgresql
```

Oracle 19c에서 PostgreSQL 16으로 전환할 때의 변경 계획을 미리 보려면 아래 한 줄을 사용하세요. 분석 명령을 먼저 실행할 필요는 없습니다.

```shell
java -jar jsm.jar convert --source "project" --from oracle --to postgresql --from-version 19c --to-version 16 --output .jsm/migration --dry-run
```

### 새 폴더로 내보내기

원본을 유지하거나 파일 시스템에서 원본 교체를 지원하지 않을 때 사용합니다. 다음 예시는 `project`를 분석하고 변경 파일만 `migrated`로 내보냅니다. 두 출력 경로는 새 경로로 지정하세요.

**1. 새 계획 만들기 · 이미 계획이 있으면 생략하세요.**

```shell
java -jar jsm.jar c -s project -f oracle -t postgresql -o .jsm/migration
```

**2. 변경 파일만 내보내기 · 계획 경로와 새 출력 폴더를 지정하세요.**

```shell
java -jar jsm.jar ap -p .jsm/migration/plan.json -o migrated
```

**이미 계획이 있다면 두 번째 명령만 실행하세요.** `-p`에는 콘솔에 표시된 실행 폴더 안의 실제 `plan.json` 경로를 넣습니다. 적용 시 계획과 입력을 다시 대조합니다. 계획 생성 이후 원본이나 설정이 달라졌다면 새 계획이 필요합니다.

`convert -o`는 계획과 보고서를 저장할 위치입니다. `apply -o`는 변경된 파일을 내보낼 위치입니다. 변경하지 않은 파일은 복사하지 않습니다.

[↑ 작업별 목차](#기능별-바로가기)

## 2. 지원 DB 및 의미 계약

| DB ID | 기준 버전 | 주요 주의점 |
| --- | --- | --- |
| oracle | 19c | 빈 문자열/NULL, DATE의 시간, NLS, ROWNUM, NUMBER |
| postgresql | 16 | 문자열/시간대, 배열·JSON, NULL 정렬, cast |
| mysql | 8.0 | sql_mode, 문자셋·collation, unsigned, zero date |
| mariadb | 10.11 | MySQL과 다른 기능·버전·Oracle mode |
| sqlserver | 2022 | SET, compatibility level, DATETIME2, TOP, OUTPUT |
| tibero | 7 | Oracle과 구별되는 버전별 동작, SQL·routine 경계 |

**Oracle, PostgreSQL, MySQL, MariaDB, SQL Server, Tibero 6종 DB 간 전체 30방향을 지원합니다.** 각 DB를 원본으로 선택하고 나머지 5종 중 하나를 대상으로 지정합니다.

행은 원본 DB, 열은 대상 DB입니다. ✓는 변환 계획을 생성할 수 있는 방향을 나타냅니다. 같은 DB(—)는 `analyze`로 분석할 수 있습니다. 개별 SQL의 변환 가능 여부는 구문, 타입 및 세션 조건에 따라 달라집니다. 정적 검증은 DB에서 실행한 결과를 보증하지 않습니다.

| 원본 ↓ / 대상 → | Oracle | PostgreSQL | MySQL | MariaDB | SQL Server | Tibero |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Oracle | — | ✓ | ✓ | ✓ | ✓ | ✓ |
| PostgreSQL | ✓ | — | ✓ | ✓ | ✓ | ✓ |
| MySQL | ✓ | ✓ | — | ✓ | ✓ | ✓ |
| MariaDB | ✓ | ✓ | ✓ | — | ✓ | ✓ |
| SQL Server | ✓ | ✓ | ✓ | ✓ | — | ✓ |
| Tibero | ✓ | ✓ | ✓ | ✓ | ✓ | — |

<details>
<summary>Oracle과 SQL Server 버전 표기</summary>

Oracle의 `--from-version`과 `--to-version`은 `11gR2`, `12cR1`, `12cR2`, `23ai`를 각각 `11.2`, `12.1`, `12.2`, `23`으로 해석합니다. 패치 버전과 `COMPATIBLE`은 별도로 확인합니다.

SQL Server의 `--from-version`과 `--to-version`에는 출시 연도 또는 JDBC 주 버전을 지정합니다. 예를 들어 `2022`와 `16`은 같은 버전으로 해석합니다. `16.0`처럼 부 버전까지 지정하면 로컬 버전 근거의 부 버전까지 대조합니다.

[Microsoft SQL Server 버전 및 빌드 표](https://learn.microsoft.com/en-us/troubleshoot/sql/releases/download-and-install-latest-updates)

</details>

<details>
<summary>버전별 규칙을 명령으로 조회하기</summary>

`ls -f 원본DB -t 대상DB`로 해당 방향의 변환 규칙 후보와 전제를 조회합니다. 예를 들어 `java -jar jsm.jar ls -f tibero -t mariadb`는 Tibero에서 MariaDB로 가는 후보를 표시합니다.

역방향은 `java -jar jsm.jar ls -f mariadb -t tibero`로 조회합니다. `-F json`은 DB 기준 버전과 방향을 구조화하고, `e -r 규칙ID`는 적용 조건·검증 방법·시험 ID와 공식 문서 근거를 표시합니다.

`java -jar jsm.jar e -r predicate.json-member -F json`에서 `testId`는 대표 시험, `testIds`는 대표 시험을 포함한 관련 시험 목록입니다. Java API의 `explain`은 목록을 공백으로 구분합니다. 시험 ID는 검증 항목을 식별하며 실행 결과는 별도로 확인합니다.

실제 변환은 입력의 DB 버전, 타입, 세션과 구문을 확인하고, 버전을 생략하면 `unspecified` 프로필을 사용합니다.

**터미널에서 규칙 확인**

```shell
java -jar jsm.jar ls -f mysql --from-version 8.0.31 -t postgresql --to-version 16
```

**자동화에 사용할 JSON으로 확인**

```shell
java -jar jsm.jar dialects --from mysql --from-version 8.0.31 --to postgresql --to-version 16 --format json
```

버전 옵션을 하나 이상 지정하면 JSON의 `profiles.from.productionSupport`와 `profiles.to.productionSupport`에서 지정한 DB의 구문별 판정을 확인할 수 있습니다. Java에서는 `DialectProfile.productionSupport()`를 사용합니다.

`ALLOWED`는 구문 버전 조건 충족, `FORBIDDEN`은 JSM의 적용 범위 밖, `UNKNOWN`은 버전 정보 부족을 뜻합니다. 예를 들어 MySQL `8.0`만으로는 `JSON_SCALAR`의 패치 조건을 확정할 수 없습니다. 변환 규칙 후보에는 별도의 타입·세션·바인딩 검증이 필요합니다.

</details>

<details>
<summary>SQL 종류별 지원 범위와 반환값</summary>

지원 기능군: SELECT/조인/서브쿼리/집합 연산, CTE/재귀/계층, 그룹/집계/window, 페이지네이션, DML/upsert/생성키, 테이블·뷰·인덱스·제약·시퀀스 DDL, 문자열·숫자·시간·NULL·JSON/XML/binary·정규식·시스템 함수, 세션/트랜잭션/lock 및 vendor extension 진단. 기능별 실제 변환 조건은 카탈로그를 조회하세요.

프로시저 호출과 본문의 탐지·진단은 일반 SQL 변환과 구분하며 모든 프로시저 언어의 자동 이식이나 운영 데이터 이전은 제공하지 않습니다.

PostgreSQL과 SQL Server 사이에서 명시적으로 변환한 논리값과 정확한 부동소수점 값은 하위 조회, `UNION ALL`, `LAG`와 `LEAD`에서도 타입을 대조합니다. `MIN`과 `MAX`로 부동소수점 값을 선택할 때는 입력의 표현 가능성을, 이전 행이나 다음 행을 선택할 때는 정렬 키의 유일성도 확인합니다.

문자열 반환은 길이와 공백, 초 포함 여부 및 소수 초 자릿수까지 비교합니다. 예를 들어 출력 형식이 `HH24:MI`여도 원본 `TIMESTAMP` 리터럴의 소수 초 9자리를 대상이 수용할 수 없으면 끝자리 0도 생략하지 않고 `TIMESTAMP_PRECISION_LOSS`로 안내합니다.

날짜·수치 객체는 원래 타입의 관측 계약을 유지합니다. NULL과 빈 문자열, 정렬, 중복, 예외와 부작용도 계약에 포함됩니다. 예를 들어 9자리 소수 초를 대상 타입이 저장할 수 없는 경우 임의 절삭하지 않습니다.

</details>

<details>
<summary>MyBatis·iBATIS 바인딩과 날짜 타입</summary>

MyBatis와 iBATIS의 기본 `ByteTypeHandler`를 `TINYINT`에 명시하면 Java `byte`의 범위인 -128~127과 DB 컬럼의 저장 범위를 따로 확인합니다.

동적 MyBatis SQL에서 `_parameter.id`는 호출 시 전달한 객체의 속성을 가리킵니다. 같은 이름의 반복 변수와 구분합니다. 복합 `selectKey`는 `keyProperty`와 `keyColumn`의 개수와 순서를 맞추고 중복 속성이나 빈 항목을 제거하세요.

결과 매핑은 JDBC 타입, TypeHandler, 값을 받는 Java 타입을 함께 확인합니다.

MyBatis의 `LocalDateTypeHandler`, `LocalTimeTypeHandler`, `LocalDateTimeTypeHandler`는 각각 `LocalDate`와 `DATE`, `LocalTime`과 `TIME`, `LocalDateTime`과 `TIMESTAMP`로 명시한 입력을 분석합니다.

`LocalTime`과 JDBC `setObject(index, time, Types.TIME)`은 날짜를 덧붙이지 않고 가능한 모든 입력의 소수 초 정밀도를 확인합니다.

예를 들어 `#{at,javaType=java.time.LocalDateTime,jdbcType=TIMESTAMP,typeHandler=org.apache.ibatis.type.LocalDateTimeTypeHandler}`의 호출자가 `parse` 또는 정수 인자의 `of`로 값을 구성하면 각 경로의 날짜 범위와 필요한 소수 초 자릿수를 대조합니다.

날짜 구성 요소가 유효하지 않거나 경로별 근거가 부족하면 값을 추정하지 않습니다. Java 코드가 명시한 날짜·시각 가감과 `truncatedTo`의 결과도 추적합니다. 예를 들어 `stamp.truncatedTo(ChronoUnit.MICROS)`는 마이크로초 단위까지 전달합니다. 원래 코드에 없는 절삭은 추가하지 않습니다.

시간대 없는 `CAST`에서 소수 초 자릿수를 생략하면 원본 방언의 정밀도를 확인합니다. 예를 들어 MySQL의 `CAST(NULL AS DATETIME)`을 PostgreSQL로 옮길 때는 `CAST(NULL AS TIMESTAMP(0))`으로 자릿수를 명시합니다.

컬럼 메타데이터에서 정밀도가 누락된 경우에는 선언의 기본값을 대신 사용하지 않습니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 3. 파일 및 프로젝트 분석

| 지정 방법 | 처리 범위 |
| --- | --- |
| `-s "project"` | 폴더 아래에서 SQL이 포함된 파일을 찾습니다. |
| `-s "orders.sql"` | 지정한 파일만 처리합니다. |
| `-s "src" -s "mapper"` | 두 경로의 호출과 참조를 함께 분석합니다. |
| `-s "src" -r "shared"` | `shared`는 참조에만 사용하고 수정하지 않습니다. |

[경로별 실행 예제](#작업에-맞는-명령-선택) · [확장자·인코딩 설정](#파일-선택과-인코딩) · [사내 쿼리 형식](#사용자-정의-파라미터)

<details>
<summary>경로 중복과 파일명 처리</summary>

작업 파일·폴더를 `-s` 또는 `--source`로 반복 지정합니다. 파일 한 개를 선택하면 같은 폴더의 다른 파일은 탐색 범위에서 제외됩니다. 폴더는 하위 전체를 포함합니다. 파일명에 쉼표가 들어가도 한 경로로 취급합니다. 포함·제외 글롭은 각 루트에 상대적입니다.

여러 루트의 같은 상대경로는 `work-1`, `work-2` 등으로 구분하고 읽기 전용 참조는 `ref-1` 등으로 표시합니다. JSON의 `roots`에서 각 식별자의 실제 경로를 확인하세요.

</details>

<details>
<summary>탐색 제외 내역과 기본 확장자</summary>

탐색 제외 내역은 CLI 요약과 JSON 및 Java API의 `progress.discoveryExclusions`에서 확인합니다.

기본 제외 폴더(`DEFAULT_DIRECTORY`), 출력 폴더(`OUTPUT_DIRECTORY`), 보호 항목(`PROTECTED_ENTRY`), 사용자 제외 폴더·파일(`EXCLUDED_DIRECTORY`, `EXCLUDED_FILE`), 포함 범위 밖 파일(`OUTSIDE_INCLUDE`), 확장자 필터(`EXTENSION_FILTER`)를 구분합니다.

하위 트리를 읽지 않은 폴더는 한 건으로 집계하며, 분석 중 판별한 바이너리 파일은 따로 집계합니다.

기본 확장자: `.sql`, `.xml`, `.java`, `.qry`, `.query`, `.hql`, `.jpql`, `.properties`, `.yaml`, `.yml`, `.json`. 확장자와 구조를 함께 확인하고 실제 SQL만 선택합니다.

기본 제외: `.git`, `.svn`, `.gradle`, `.idea`, `target`, `build`, `out`, `node_modules`, JSM 작업·백업·임시 경로. 소스와 테스트의 실제 쿼리는 포함됩니다. 링크는 기본 추적하지 않습니다.

</details>

<details>
<summary>Windows 경로와 레거시 인코딩 예제</summary>

**Windows에서 매퍼 폴더의 확장자 목록 지정**

```shell
java -jar jsm.jar convert --source C:/dev/project/mapper --from oracle --to mysql --extensions xml,sql,qry --output .jsm/mapper
```

**사용자 확장자를 추가하고 vendor 폴더를 제외하며 공통 폴더는 참조만 하기**

```shell
java -jar jsm.jar convert --source C:/dev/project --from oracle --to postgresql --add-extensions custom --exclude '**/vendor/**' --reference-root C:/dev/shared --output .jsm/custom
```

**MS949로 작성된 파일 한 개 읽기**

```shell
java -jar jsm.jar convert --source C:/dev/project/legacy.sql --from oracle --to postgresql --encoding MS949 --output .jsm/legacy
```

</details>

<details>
<summary>매퍼 파일과 인코딩 판별 순서</summary>

MyBatis/iBATIS 매퍼, namespace, 공통 include, 동적 조건·반복 및 파라미터를 보존합니다. iBATIS에서 `namespace="defs"` 안의 `id="common.item"`은 `common.item`으로 참조합니다.

여러 호출자가 사용하는 SQL 조각은 모든 호출 경로가 같은 변경에 동의할 때 선언 파일 한 곳만 수정합니다. Java/JDBC/Spring JDBC/JPA native SQL은 정적으로 확인할 수 있는 SQL 소비 문맥과 원문 좌표를 사용합니다.

JPQL/HQL/Criteria/QueryDSL 및 ORM DB 종속성은 분리 진단합니다. `ORM_FUNCTION_CONTRACT_REQUIRED`는 객체 쿼리의 `function(...)`, `sql(...)`, `column(...)`처럼 DB에 의존하는 호출을 나타냅니다.

Hibernate의 `@ColumnTransformer`는 읽기와 쓰기 양쪽을, `@SQLRestriction`과 `@Formula`는 생성 쿼리의 조건과 반환 타입을 확인하세요. 사용자 정의 DML은 JDBC 인자 순서와 영향 행 수를 함께 확인합니다. 런타임에서만 생성되는 SQL은 정확히 확인 가능한 범위만 처리합니다.

JAA 연계는 선택이며 원문과 버전·해시가 일치해야 합니다.

인코딩 우선순위: 파일별 명시 설정 > 전역 명시 설정 > BOM/신뢰 가능한 선언 > UTF-8. 명시값과 BOM/선언 충돌은 오류입니다. 기본 UTF-8은 fallback이며 레거시 charset을 추측해 쓰지 않습니다. `auto`는 BOM/선언/엄격 UTF-8을 검사합니다.

UTF-8 BOM, UTF-16 LE/BE, MS949, EUC-KR 및 legacy properties ISO-8859-1 등을 지정할 수 있습니다. 변환 후에도 원본 인코딩·BOM·CRLF/LF를 유지합니다.

</details>

<details>
<summary>폴더·파일 혼합 예제와 참조 범위</summary>

**두 폴더 함께 미리보기**

```shell
java -jar jsm.jar c -s src -s mapper -f oracle -t postgresql
```

**지정한 파일 두 개만 미리보기**

```shell
java -jar jsm.jar convert --source "sql/orders.sql" --source "mapper/Customer.xml" --from oracle --to postgresql
```

**폴더와 파일을 분석하고 별도 폴더는 참조만 하기**

```shell
java -jar jsm.jar c -s src -s "sql/orders.sql" -r shared -f oracle -t postgresql
```

상대경로의 `..` 앞에는 실제로 존재하는 일반 디렉터리를 지정하세요. 예를 들어 `common/../queries`의 `common`이 파일이나 링크이면 경로를 거부합니다. `doctor`로 새 출력 경로를 확인해도 폴더는 생성되지 않습니다.

YAML의 `source.path`에는 단일 문자열 또는 경로 목록을 지정합니다. 예를 들어 `path: ['src', 'README.md']`와 `reference-roots: ['doc']`를 같은 `source` 아래에 둡니다. CLI에서 지정한 경로 목록이 해당 YAML 목록을 대체합니다.

`doctor -C migration.yml -F json`에서 경로를 확인할 수 없으면 `source[1].issue` 또는 `reference[1].issue`처럼 입력 순번별로 사유를 표시합니다. `SOURCE_AUTHORITY_CONFLICT`는 작업 경로와 참조 경로가 겹친다는 뜻입니다.

두 권한 범위가 겹치면 진단의 경로를 확인해 분리하세요.

HTML·XLSX의 **참조 관계**에서 호출 또는 include와 매퍼 선언의 위치를 확인하세요. **참조 전용 경로 영향**과 Java API `MigrationResult.getReferenceImpacts()`는 유일하게 연결된 경로 중 작업·참조 경계를 넘는 관계를 표시합니다.

API의 키는 같은 실행에서 `getReferences()`가 반환한 참조 객체입니다.

| 표시 | 의미 |
|---|---|
| `REFERENCE_CALLER_AFFECTED` | 참조 전용 호출자가 변경 계획에 포함된 SQL을 직접 또는 간접 참조 |
| `REFERENCE_TARGET_USED_BY_CHANGE` | 변경 영향을 받는 작업 대상이 참조 전용 선언을 직접 또는 중간 SQL 조각을 거쳐 사용 |
| `REFERENCE_CALLER` / `REFERENCE_TARGET` | 각각 호출부 또는 선언부가 참조 전용이며 확인된 변경 영향 없음 |

지정 범위 밖 파일은 탐색하지 않습니다. 누락된 선언은 `-r`로 추가하고 같은 작업 대상을 다시 분석하세요. 영향 표시는 참조 파일의 쓰기 권한을 변경하지 않습니다.

</details>

### 한 프로젝트에서 여러 원본 DB 사용

<details>
<summary>파일과 쿼리별로 DB 프로필 지정하기</summary>

`migration.from` 또는 `-f`는 기본 원본 DB입니다. 다른 DB를 사용하는 모듈이나 파일, MyBatis·iBATIS 매퍼에는 `source.profiles`를 지정합니다. `root`가 있으면 글롭은 해당 모듈 경로를 기준으로 적용합니다. `root`를 생략하면 각 작업·참조 루트가 기준입니다.

```yaml
source:
  path: [./app, ./legacy-ms]
  profiles:
    - {root: ./legacy-ms, glob: '**/*.sql', from: sqlserver, from-version: '2022'}
    - {glob: '**/*.xml', namespace: billing, from: oracle, from-version: '19c'}
    - {glob: '**/*.xml', namespace: billing, query-id: summary, from: postgresql, from-version: '16'}
migration:
  from: oracle
  from-version: '19c'
  to: postgresql
  to-version: '16'
```

Windows와 Linux에서 `java -jar jsm.jar c -C migration.yml` 또는 `java -jar jsm.jar convert --config migration.yml`을 실행합니다.

사용자 정의 `blocks` 형식은 `namespace` 없이 `query-id`를 지정하면 그 블록에 원본 프로필을 적용합니다. Java에서는 `SourceProfile.files("*.qry", profile).mapper(null, "summary")`로 지정합니다.

블록 안에서 나뉜 `summary/1`, `summary/2`도 이 프로필을 사용합니다. 공통 조각과 사용처의 방언·스키마·객체 매핑이 다르면 해당 그룹의 변경을 보류합니다. 매퍼에서는 namespace와 쿼리 ID를 함께 지정한 규칙이 가장 우선이며 쿼리 ID, namespace, 파일, 기본 프로필이 뒤를 잇습니다.

같은 우선순위의 규칙이 충돌한 구간은 검토 대상으로 표시합니다. 파일 규칙이 충돌해도 더 구체적인 규칙이 하나로 결정되는 매퍼 문장은 그 규칙으로 분석합니다. 원본이 충돌한 항목의 평가에는 기본 DB 대신 `UNRESOLVED`를 표시합니다.

이미 대상 방언으로 지정된 쿼리는 `ALREADY_TARGET`으로 표시하고 원문을 유지합니다. 매퍼 ID별로 한 건을 식별하며 변환·정적 검증 완료 건수에서 제외합니다.

각 프로필의 `schema`에 원본 DDL 또는 JDBC 스냅샷을 지정할 수 있습니다. `schema-mapping`, `table-mapping`, `column-mapping`으로 해당 프로필의 객체 매핑을 설정합니다.

두 테이블이 같은 대상으로 연결되거나 매핑된 열이 기존 열과 충돌하면 해당 객체를 참조하는 문장을 보호합니다. 다른 객체만 사용하는 문장은 독립적으로 분석합니다. 적용 시에는 기본적으로 미해결 항목이 하나라도 있으면 전체 변경을 보류합니다.

JSON의 `sourceProfiles`와 `statementSourceProfiles`에서 선택된 프로필을 확인하세요.

Java API는 `MigrationRequest.Builder.sourceProfile(SourceProfile)`을 사용하며 `SourceProfile.files(glob, dialectProfile)`에 `inRoot`, `mapper`, `withSchema`, `withObjectMappings`를 추가할 수 있습니다.

</details>

### 파일에서 SQL을 찾는 방법

<details>
<summary>파일 내용 판별과 누락된 스키마 처리</summary>

파일별 원본 프로필의 스키마를 읽을 수 없으면 그 프로필에 의존하는 구문과 공통 조각은 유지합니다. 같은 매퍼나 사용자 정의 블록 파일에서도 별도의 유효한 쿼리 프로필을 지정한 독립 구문은 계속 분석합니다.

기본 탐색은 하위 디렉터리에서 파일 내용과 구문을 확인합니다. 예를 들어 사내 확장자의 XML도 `mapper`와 `sqlMap` 루트로 식별합니다. Java 선언 앞에 주석이나 여러 어노테이션이 있어도 파일 내용을 확인합니다. 어노테이션 문자열 안의 세미콜론은 선언의 끝으로 취급하지 않습니다.

Java에서는 JDBC와 JPA Native SQL 호출에서 같은 블록의 지역 문자열 초기화식까지 따라갑니다. [Java 유니코드 이스케이프](https://docs.oracle.com/javase/specs/jls/se21/html/jls-3.html#jls-3.3)는 주석과 문자열을 구분하기 전에 해석합니다.

이 과정에서 개행이 생겨도 진단과 변경 위치는 원본 파일 기준입니다. Java 텍스트 블록은 들여쓰기·줄바꿈과 이스케이프를 해석해 변경 위치를 원문에 연결합니다. MyBatis 애너테이션 배열은 요소 사이에 공백 한 칸을 넣고 전체 SQL의 양끝 공백을 제거한 결과로 분석합니다.

최상위 클래스의 `private static final String`은 같은 클래스의 여러 메서드에서 `SQL` 또는 `Test.SQL` 형태로 직접 전달할 수 있습니다. 필드 조회나 다른 용도가 확인되면 변경을 보류합니다. 여러 호출이 문자열을 공유하면 모든 사용처와 바인딩 계약이 일치할 때 선언을 한 번만 수정합니다.

재할당·외부 전달·미확정 호출이 있으면 원문을 유지합니다. 같은 PreparedStatement를 여러 번 실행할 때 각 실행의 바인드 타입과 순번을 확인하며 `clearParameters()` 이후에는 다시 지정한 값만 사용합니다.

실행 위치가 확인되지 않은 Java 문자열과 사용자 파일의 SQL 후보는 원본 위치와 검토 사유를 보고합니다. `--extensions`를 명시하면 해당 확장자로 탐색을 제한할 수 있습니다.

</details>

<details>
<summary>파라미터 값 흐름과 날짜·시간 형식</summary>

진단의 `valueFlow`는 확인한 값의 처리 순서를 보여줍니다. CLI, JSON, HTML 및 XLSX에서 같은 흐름을 확인할 수 있습니다. 예를 들어 `TO_DATE(#{value}, #{mask})`의 두 번째 바인딩은 DB가 해석하는 포맷입니다.

진단이 이 인자를 가리키면 호출자가 전달하는 마스크의 범위와 사용 위치를 확인하세요. 예를 들어 PostgreSQL에서 포맷 인자가 `pg_catalog.concat(TRIM(?), ?)`이면 두 값의 조합을 확인합니다.

첫 값이 `HH24:`이고 두 번째 값이 `MI` 또는 `SS`라면 출력 폭은 같아도 분과 초의 의미가 달라 원문을 유지합니다. 바인딩 값은 변환 SQL에 삽입하지 않습니다. CTE나 파생 테이블의 컬럼을 포맷으로 사용하면 각 분기가 같은 값을 반환하는지 확인하세요.

외부 조인으로 NULL이 생길 수 있으면 고정 포맷으로 처리하지 않습니다. 첫 번째 인자가 가공된 날짜 문자열이면 실제 JDBC 타입, 캘린더, 시간대와 잘못된 날짜의 처리 결과를 대조하세요. MyBatis의 `<bind>`는 매퍼에서 평가합니다.

MyBatis와 iBATIS에서 정수 범위를 좁히는 형변환은 매퍼의 JDBC 타입과 기본 타입 핸들러, 해당 문장을 호출하는 Java 코드의 값 범위를 함께 확인합니다.

예를 들어 `INTEGER` 입력을 `SMALLINT`로 바꿀 때 한 호출자가 7을 넘겨도 다른 호출자가 40000을 넘길 수 있으면 안전하다고 판정하지 않습니다. 호출자가 여러 곳이면 모두 분석 경로에 포함하세요. Java의 `null`은 매퍼가 타입을 확정한 경우에만 해당 타입의 SQL `NULL`로 취급합니다.

문자열을 가변 길이 문자 타입으로 직접 변환할 때는 명시한 `VARCHAR` 입력과 `java.lang.String`, 기본 `StringTypeHandler`를 대조합니다. 예를 들어 한글 두 글자 `한글`은 문자 기준으로 2칸, UTF-8 바이트 기준으로 6바이트가 필요합니다.

매퍼에서 확인한 길이 정보만으로 날짜·숫자의 포맷 문자열을 결정하지 않습니다.

12시간제는 자정과 정오가 모두 `12`로 표시됩니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html)의 `%r`은 [PostgreSQL](https://www.postgresql.org/docs/16/functions-formatting.html)의 `HH12:MI:SS AM`에 대응합니다.

`00:03:04`와 `12:03:04`의 표시 결과는 각각 `12:03:04 AM`과 `12:03:04 PM`입니다.

[MariaDB](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/date_format)의 `%p`는 세션 언어에 따라 달라지므로 영문 표기를 가정하지 않습니다.

예를 들어 MySQL·MariaDB에서 `DATE_FORMAT(TIMESTAMP '2024-02-29 07:08:09', '%H:%i') IS NOT NULL`은 PostgreSQL에서 `pg_catalog.to_char(TIMESTAMP '2024-02-29 07:08:09', 'HH24:MI') IS NOT NULL`로 계획합니다.

시간과 분의 표시 폭, 구분자, NULL 판정, 날짜 리터럴이 유지됩니다. 표시 문자열을 반환 컬럼으로 사용하는 경우에는 JDBC 결과 타입과 길이도 확인해야 합니다.

[PostgreSQL 포맷 모델](https://www.postgresql.org/docs/16/functions-formatting.html) · [MySQL DATE_FORMAT](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html#function_date-format) · [MariaDB DATE_FORMAT](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/date_format)

</details>

<details>
<summary>SQL 스크립트와 클라이언트 명령</summary>

독립 조회만 있는 스크립트는 DB 클라이언트가 현재 조회를 한 번 제출하는지 확인한 뒤 필요한 세미콜론만 남깁니다. 아래 명령은 파일 안에서 분석하며 클라이언트를 실행하지 않습니다.

| 원본 클라이언트 | 변환 가능한 구분자 | 원문을 유지하는 예 |
| --- | --- | --- |
| SQL Server sqlcmd | `GO`, `GO 1` 및 공백 뒤의 `--` 주석. 대상 방언에 필요한 경우 `--` 직후 구분 공백 하나만 추가 | `GO 2`, 명령 줄의 블록 주석 |
| Oracle SQL*Plus, Tibero tbSQL | 미제출 조회 다음 줄의 `/` | 세미콜론으로 이미 실행한 뒤의 `/` |
| PostgreSQL psql | 인자 없는 `\g` | 빈 버퍼, `\gx`, 결과 파일 지정 |
| MySQL mysql, MariaDB mariadb | 인자 없는 `\g` | 세로 출력 `\G`, 사용자 정의 구분자와 함께 사용 |

`CLIENT_TERMINATION_PATH_REQUIRED`는 종료 명령 뒤의 SQL에 실행 근거가 필요하다는 뜻입니다. SQL*Plus의 `EXIT`·`QUIT`, psql의 `\q`·`\quit`, sqlcmd의 `:EXIT`·`:QUIT`, MySQL·MariaDB의 `\q` 등은 해당 스크립트 안에서 판단합니다.

뒤따르는 SQL은 원문을 보존하고 별도 스크립트는 계속 분석합니다.

SQL*Plus의 `STA`, `CONN`, `DISC` 등은 전체 명령과 같이 처리합니다. 외부 스크립트를 호출하거나 접속을 바꾼 뒤에는 앞서 확인한 세션 설정을 후속 SQL에 적용하지 않습니다.

트랜잭션, 바인딩 또는 외부 상태에 의존하는 배치는 검토 사유를 확인하세요. 변환 시 조회와 구분자를 하나의 의존 그룹으로 관리하며 한 문장이라도 검증에 실패하면 해당 배치 편집을 적용하지 않습니다.

</details>

<details>
<summary>정수 연산과 Java 입력값 범위</summary>

SQL의 정수 XOR은 PostgreSQL의 `#`, SQL Server·MySQL·MariaDB의 `^`를 구별합니다. 복합 피연산자는 괄호로 묶어 연산 순서를 명시하세요. 부호와 중간 결과 범위가 확인되는 경우에만 연산자 구간을 바꿉니다.

`Integer.parseInt(code, 16)`과 같은 정수 변환은 모든 입력 후보와 진법, 반환 범위를 확인합니다. `setInt` 등 기본형 setter에 `Integer` 값을 전달할 때 NULL 검사 후 재대입한 값에는 이전 검사를 적용하지 않습니다. JDBC 타입을 명시한 `setObject`의 SQL NULL과 구분합니다.

Java 조건식과 `Math.min`·`Math.max`에서는 개별 후보와 연속 범위를 구분합니다. 예를 들어 `Math.min(flag ? 1 : 12, Math.max(x, 12))`가 JDBC에 전달하는 값은 1과 12뿐입니다.

Java와 SQL의 정수 비트 연산은 각 단계의 타입과 부호를 확인한 뒤 입력 구간에서 가능한 결과의 최솟값과 최댓값을 계산합니다. 예를 들어 8~11 범위의 정수에 `& 7`을 적용하면 결과 범위는 0~3입니다.

Java 정수 인자는 전달 전 타입 변환, 비트 연산과 시프트, `Math`·`StrictMath`의 정수 `abs`·`min`·`max`를 추적합니다. 예를 들어 `p.setInt(1, Math.max(1, flags & 15))`에서 `flags`가 int라면 전달 범위는 1부터 15까지입니다.

서로 다른 정수 후보가 64개를 넘으면 범위로 판단하며 계산한 값을 SQL에 삽입하지 않습니다. `String.format(Locale.ROOT, "%05.2f", amount)`처럼 명시한 ROOT·US 로케일과 확인된 BigDecimal 값은 소수점 반올림과 앞자리 채움 이후의 문자열 길이를 대조합니다.

`%2$s%1$04d`처럼 순번을 지정하거나 `%1$02d%<03d`처럼 직전 인자를 다시 쓰는 경우 실제 인자 순서와 폭을 추적합니다. 음수의 `%x`·`%o` 변환은 전달된 정수 타입의 비트 폭을 따릅니다. 문자열 `%s`의 폭과 표시 길이, 정수 `%d`의 앞자리 0도 함께 확인합니다.

MyBatis의 `#{item.id,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}`는 JDBC 정수 입력의 근거를 제공합니다.

기본 XML 언어 드라이버의 prepared 문에서 SQL을 계획한 뒤 변경 후보의 JDBC SQL과 바인딩 선언을 대조합니다. 사용자 TypeHandler와 주석 안의 바인딩은 검토 사유를 확인하세요.

</details>

<details>
<summary>Java 문자열·DTO·Map에서 전달한 값</summary>

Java `String.length()`는 UTF-16 코드 단위 수를 반환합니다. 예를 들어 `"한😀 ".length()`의 결과는 4입니다. 같은 문자열의 전체 코드 포인트 수는 3이고, `getBytes(StandardCharsets.UTF_8)`로 만든 배열 길이는 8입니다.

`UTF_16BE`와 `UTF_16LE`는 코드 단위당 2바이트입니다. `US_ASCII`와 `ISO_8859_1`은 모든 문자열 후보를 손실 없이 표현할 수 있는지 확인합니다. `Arrays.copyOfRange`는 끝 위치가 원본보다 클 때 채워지는 바이트도 결과 길이에 포함합니다.

인코딩을 지정하지 않은 `getBytes()` 호출에는 UTF-8 길이를 적용하지 않습니다. JDBC `setNString`과 `Types.NVARCHAR`로 전달한 값은 국가 문자 타입으로 추적하며 일반 `VARCHAR`와 자동으로 호환된다고 가정하지 않습니다.

MyBatis의 `javaType=java.lang.String,jdbcType=NVARCHAR,typeHandler=org.apache.ibatis.type.NStringTypeHandler`는 국가 문자 바인딩으로 분석합니다. iBATIS에 이 MyBatis 핸들러를 적용하지 않습니다.

DTO 생성자·setter에서 저장한 문자열에 getter나 레코드 접근자가 추가로 적용한 가공도 호출 순서대로 분석합니다. 저장 시 NULL을 허용하더라도 읽을 때 별도 검사 없이 `trim()`을 호출하면 안전한 전달로 판단하지 않습니다. 접두사와 접미사는 보고서에 원문을 남기지 않고 길이와 공백 정보를 사용합니다.

`Map.copyOf`와 `Collections.unmodifiableMap`으로 감싼 매퍼·Spring JDBC 파라미터는 원본 Map 생성식까지 연결할 수 있을 때 입력을 분석합니다. `Map.copyOf`는 NULL 값을 허용하지 않습니다. 읽기 전용 래퍼만으로 내부 값이 확정되지는 않습니다.

Java 문자열의 실행 후보가 32개를 넘으면 모든 분기에서 확인한 길이 범위와 NULL 가능성을 사용합니다. 예를 들어 `key.substring(1, 4).repeat(2)`는 모든 입력이 ASCII이고 최소 4자이면 결과가 6자입니다.

DTO 생성자와 setter에서 `x == null ? null : x.trim().substring(0, 2).repeat(2)`처럼 상수 인자를 사용하면 NULL 분기를 분리하고 Java 호출 순서대로 길이를 계산합니다. Java의 `substring` 인덱스는 UTF-16 단위입니다.

`"A 한 Z".substring(1, 4).repeat(3).trim()`은 반복 사이의 공백이 남아 7자이고 UTF-8로 13바이트입니다. 한글 음절은 한 단위, 보조 문자는 두 단위로 계산합니다. 인덱스가 범위를 벗어날 수 있거나 UTF-16 경계가 불명확하면 해당 근거를 사용하지 않습니다.

날짜나 숫자 포맷 인자에는 실제 마스크 근거가 필요합니다.

 `JPA_NATIVE(12,8) → ARGUMENT[2] → SQL_BIND`는 Java 12행 8열의 호출에서 두 번째 논리 인자를 확인하라는 뜻입니다. `SPRING_JDBC`도 같은 좌표를 사용합니다. 진단의 SQL 행·열은 해당 마커를 가리킵니다. 인자를 특정할 수 없으면 순번을 생략합니다.

</details>

<details>
<summary>매퍼 인자 이름과 타입 추적</summary>

**파라미터 값 흐름**에는 확인된 Java 값 생성 위치, 호출 위치, 매퍼 바인딩 위치가 표시됩니다. JSON에서는 `references[].parameterFlows`에 같은 정보가 있습니다. `targetPath`와 `targetId`는 호출된 매퍼 문장을 가리킵니다.

다른 파일의 공통 SQL을 포함하면 `bindPath`, `bindLine`, `bindColumn`은 파라미터가 실제로 작성된 파일과 행·열을 가리킵니다. 예를 들어 새 지역 `HashMap`에 날짜 문자열을 넣고 `SqlSession.selectOne`에 전달하면 포맷 생성부터 날짜 함수 인자까지 추적합니다.

분기 대입·별칭·외부 호출의 영향을 확정할 수 없으면 그 경로의 포맷 근거를 보류합니다. `DECLARATION_MATCH`는 유일한 선언 위치가 확인됐다는 뜻입니다. JDBC 타입·시간대·오류 처리 및 대상 DB의 실행 동등성은 별도로 검증합니다.

Java 매퍼 오버로드는 선언 타입으로 선택합니다. 예를 들어 `lookup(Number)`와 `lookup(int)`가 있으면 `Integer` 인자는 `Number` 쪽에 연결됩니다. `Leaf extends Base`와 `Base implements Key`가 다른 파일에 있는 경우 두 선언도 분석 경로에 포함하세요.

`lookup(Key)`와 `lookup(Object)` 중 `Leaf` 인자는 `Key` 쪽에 연결됩니다. 상위 선언이 누락되거나 후보가 둘 이상 동등하게 적용되면 해당 호출의 값 범위를 확정하지 않습니다. 이 선택만으로 실제 JDBC 타입을 확정하지 않습니다.

MyBatis 매퍼의 `int read(int value)`처럼 `@Param` 없이 스칼라 하나를 넘기면 `#{external,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}`처럼 이름이 다른 직접 바인딩도 추적합니다.

중첩 속성이나 반복 변수에는 이 값을 대입하지 않습니다. 여러 인자를 넘기면 `RowBounds`와 `ResultHandler`를 빼고 `param1`, `param2` 순으로 연결합니다. 실제 인자명이나 `@Param`이 이 이름과 충돌할 때는 번호만으로 값을 판단하지 않습니다.

매퍼 프록시에 생성자로 만든 DTO 하나를 넘기면 `id` 같은 속성명을 직접 추적합니다. `new Envelope(new Key(19))`처럼 직접 중첩한 생성자는 내부 8단계까지 선언과 getter를 대조합니다.

`@Param("req")` 인자의 `req.key.id`와 `param1.key.id`가 같은 record를 가리키면 두 경로 모두 OUT 파라미터나 생성 키의 쓰기 대상으로 사용할 수 없습니다. @Param으로 filter를 지정하면 filter.id와 위치 별칭 param1.id를 선언 타입과 대조합니다.

명시한 이름과 위치 별칭이 충돌하면 명시한 이름을 우선합니다.

같은 DTO에 `@Param("bill")`과 `param1` 이름이 부여되면 `bill.amount`와 `param1.amount`는 같은 속성입니다. 여러 OUT 인자나 생성 키에 같은 속성을 지정하면 `MAPPER_OUTPUT_PATH_CONFLICT`가 표시됩니다.

Java record 구성 요소는 입력으로만 사용하세요. OUT·INOUT 또는 생성 키가 확인된 레코드 구성 요소에 쓰이면 `MAPPER_OUTPUT_READ_ONLY`가 표시됩니다.

MyBatis 3.5.19의 Java record 입력은 구성 요소 순서와 이름을 생성자 인자 및 접근자에 연결합니다. 기본 생성 경로와 단일 표준 생성자에서 직접 복사와 문자열 trim, null 검사 후 trim을 추적합니다.

값을 다시 계산하는 접근자나 해석할 수 없는 생성자에는 원래 인자의 길이·타입 근거를 적용하지 않습니다. iBATIS에는 이 접근자 규칙을 적용하지 않습니다.

</details>

<details>
<summary>MyBatis 호출과 공통 SQL 참조</summary>

MyBatis `SqlSession`과 iBATIS `SqlMapExecutor`·`SqlMapClient`·`SqlMapSession` 호출은 메서드와 인자 수로 입력 객체의 위치를 확인합니다.

예를 들어 `selectMap(id, mapKey)`의 두 번째 인자는 결과 키이고 `selectMap(id, params, mapKey)`의 두 번째 인자는 SQL 입력입니다. iBATIS의 짧은 호출 ID에 여러 선언이 대응하면 매퍼 설정과 호출 ID를 확인하세요.

이들 호출에 전달한 DTO에서 생성자 인자가 불변 필드에 저장되고 getter가 그 값을 반환하면, 선언 파일과 호출 파일을 함께 색인합니다. 예를 들어 `new QueryArgs(17)`이 `long` 생성자 인자와 `long getId()`를 사용하면 매퍼에 전달하는 `id`의 타입은 `Long`입니다.

XML의 `IntegerTypeHandler`와 충돌하면 해당 문장을 검토 대상으로 표시합니다. 생성자나 매퍼 메서드의 이름과 인자 수가 같으면 선언 타입과 인자 순서를 대조합니다. 정수 기본형의 확대 변환을 먼저 검사합니다. 이 단계에서 적용 가능한 선언이 없으면 박싱과 언박싱 후 확대 변환을 확인합니다.

모든 위치에서 가장 구체적인 후보가 하나일 때만 선택하며 서로 다른 인자에서 우선순위가 엇갈리거나 타입 정보가 없는 `null` 때문에 구분할 수 없는 호출은 보류합니다.

DTO 생성자나 setter의 `this.code = x.trim()`과 `this.code = x == null ? null : x.trim()`을 구분합니다. 후자는 NULL을 유지하며, 두 경우 모두 공백 제거 후 길이와 빈 문자열 가능성을 대조합니다.

MyBatis `session.getMapper(Reports.class)`로 얻은 인터페이스의 메서드를 호출하면, 확인된 `@Param("id") long id`의 값이 XML이나 정적 애너테이션 SQL의 `#{id}` 및 `#{param1}` 바인딩에 어떻게 전달되는지 대조합니다.

단일 상속 매퍼에서는 자식 인터페이스의 SQL부터 찾고, 없으면 메서드 선언 인터페이스까지 순서대로 찾습니다. 다중 상속에서 두 경로가 같은 조상 메서드와 같은 SQL에 도달하면 하나로 연결합니다. 서로 다른 부모에 같은 시그니처가 있거나 SQL 소유자가 모호하면 해당 호출과 관련 SQL을 검토 대상으로 둡니다.

파라미터 이름은 선택한 Java 메서드의 선언을 따릅니다. `MAPPER_OUTPUT_TYPE_CONFLICT`는 OUT·INOUT 또는 `selectKey`의 반환 타입이 Java 수신 속성 타입과 충돌한다는 뜻입니다.

예를 들어 `@Param("input")`의 `input.row.id`와 `param1.row.id`는 같은 필드를 가리킬 수 있습니다. 매퍼의 `jdbcType`과 타입 핸들러, DTO 선언을 함께 확인하세요.

`REFERENCE_MAPPER_METHOD_REQUIRED`가 표시되면 인터페이스 선언을 작업 또는 참조 경로에 포함하고 동명 메서드와 인자 타입을 확인한 뒤 재분석하세요.

[MyBatis ParamNameResolver](https://mybatis.org/mybatis-3/xref/org/apache/ibatis/reflection/ParamNameResolver.html)

다른 매퍼의 `<include refid="shared.expr"/>`를 분석하려면 두 파일을 작업 또는 참조 범위에 포함하세요. 중첩된 짧은 `refid`는 해당 조각을 선언한 namespace에서 찾습니다. `FRAGMENT_DEFINITION`은 변경이 없는 공유 조각 선언입니다.

MyBatis 또는 iBATIS 조각을 변경하려면 선언 파일과 중간 조각, 모든 호출 파일을 `-s`로 함께 지정하세요. iBATIS에서는 전체 이름과 짧은 ID 모두 확인합니다.

모든 호출에서 SQL 변경과 MyBatis의 `_databaseId` 변경이 일치하고 변경 후 각 실행 경로가 검증되면 선언 파일에서 한 번만 변경합니다. 참조 전용 파일이 필요하거나 호출별 변경이 충돌하면 연결된 변경을 보류합니다. 공통 SQL의 의존 그룹에는 조각 선언과 실제 사용처를 포함합니다.

같은 파일의 독립 쿼리는 별도로 판단합니다. 동적 참조의 대상이 불명확하면 해당 프레임워크의 조각을 보호합니다. 매퍼 형식 자체를 판별할 수 없는 경우에는 두 프레임워크 모두 보호합니다. SQL 건수는 소비 구문에서 셉니다.

다른 파일의 조각과 관련된 진단은 호출 위치와 함께 `fragmentLocation`에 조각의 파일·행·열을 표시합니다. `SHARED_FRAGMENT_EDIT_REQUIRED`가 나오면 공유 조각을 바꿔야 하는 소비 위치들을 함께 검토하세요.

</details>

<details>
<summary>Java 텍스트 블록과 JSON·YAML·XML·properties 설정</summary>

Java 패턴에서 `Y`는 주 기준 연도, `SimpleDateFormat`의 `y`는 달력 연도입니다. Java와 DB 포맷 양쪽의 연도 기준을 확인했고 두 기준이 다르면 `FORMAT_YEAR_BASIS_REVIEW`가 표시됩니다.

`producerYear`와 `expectedYear`를 확인하고 호출자가 사용하는 달력·로캘의 연말과 연초 값을 대조하세요. 보고서는 필드와 반복 횟수를 표시하며 실제 입력값을 숨깁니다.

[Java 8 SimpleDateFormat](https://docs.oracle.com/javase/8/docs/api/java/text/SimpleDateFormat.html)

Java 텍스트 블록, properties, 큰따옴표로 감싼 YAML 값에서 변경 구간의 문자 수가 같고 줄 연결 위치를 확인할 수 있으면 역슬래시·개행·들여쓰기를 그대로 둡니다.

`STRUCTURED_CONTINUATION_REVIEW` 또는 `JAVA_PATCH_CROSSES_LITERAL`이 표시되면 줄 연결을 SQL 토큰 밖으로 옮긴 뒤 다시 분석하세요.

사내 확장자에서도 JSON 객체·배열, 문서 시작 표시 또는 중첩 매핑·인용 값·블록 값이 있는 YAML, 키의 이스케이프(`\:`, `\=`, `\ `), 유니코드 이스케이프 또는 줄 연결을 사용하는 properties 할당문을 내용으로 식별합니다. 키 경로를 지정하지 않으면 SQL 후보를 원래 파일의 행·열로 안내하고 파일은 그대로 둡니다.

JSON·YAML에서 SQL 문자열의 위치를 아는 경우 `source.formats`에 `glob`, `format: json` 또는 `format: yaml`, `key-paths: ['queries.*.sql']`을 지정합니다. 별표는 맵 키 또는 배열 인덱스 한 단계를 뜻합니다.

JSM은 선택한 문자열의 원문 좌표에 변경을 계획하고 문서 전체를 다시 읽어 키·값·순서를 대조합니다. 중복 키, YAML 앵커·별칭, 사용자 태그와 불명확한 경계는 해당 위치에서 검토합니다.

사용자 정의 XML은 루트 요소부터 점으로 연결하고 속성은 마지막에 `@이름`으로 지정합니다. 접두사가 있으면 `q:root.q:item.@q:sql`처럼 원문 그대로 적습니다. 선택한 경로에서 같은 접두사나 기본 네임스페이스의 URI가 달라지면 `XML_NAMESPACE_CONFLICT`로 변경을 보류합니다.

속성에 직접 입력한 개행과 탭은 XML 규칙에 따라 공백으로 읽습니다. 한 줄 SQL 주석을 끝내는 개행은 `&#10;`으로 표현하세요. 다음 설정은 `<queries><entry sql="…"><body>…</body></entry></queries>`에서 두 SQL을 선택합니다.

Java API에서는 `SourceFormat.values("**/*.data", "xml", Arrays.asList("queries.entry.body", "queries.entry.@sql"))`을 사용합니다.

```yaml
source:
  formats:
    - glob: '**/*.data'
      format: xml
      key-paths: ['queries.entry.body', 'queries.entry.@sql']
```

`*`는 요소 한 단계만 선택합니다. 속성은 이름을 명시하세요. 일반 텍스트와 CDATA가 이어지면 원래 공백과 개행을 유지해 읽습니다. 개별 변경이 두 구간에 걸치면 원문을 보호합니다. 변경 문자열이 주변 문자와 합쳐져 CDATA를 닫는 `]]>`가 되면 `CDATA_BOUNDARY_CHANGED`로 보고합니다. 자식 요소나 주석으로 텍스트가 분리되면 해당 요소를 보류하고 독립된 SQL을 계속 분석합니다. [XML 1.1](https://www.w3.org/TR/xml11/#sec-line-ends)에서 직접 입력한 NEL·줄 구분자·CR+NEL은 본문과 CDATA에서 개행 하나로, 속성에서 공백 하나로 읽습니다. 문자 참조로 지정한 값은 그대로 유지합니다. XML 문자 참조를 해석한 뒤 원본 위치에 연결하며 따옴표와 비SQL 영역을 보존합니다. MyBatis·iBATIS 매퍼와 JPA 매핑은 전용 분석을 사용하므로 사용자 정의 XML 규칙에서 제외하세요.

Java properties의 `format: properties`는 역슬래시 이스케이프를 해석한 키 이름을 사용합니다. `key-paths: ['queries.*']`는 `queries.orders`와 일치하며 별표는 점으로 나눈 한 구간에 해당합니다.

줄을 연결한 SQL도 Java가 읽는 값 기준으로 분석하고, 계획의 변경 좌표는 원래 물리적 줄을 가리킵니다. 중복 키나 잘못된 유니코드 이스케이프는 파일 위치와 함께 표시됩니다.

[Java Properties 형식](https://docs.oracle.com/javase/8/docs/api/java/util/Properties.html#load-java.io.Reader-)

</details>

### 프로시저 호출과 조회 결과

<details>
<summary>JDBC 프로시저 호출과 OUT 반환값</summary>

[JDBC CallableStatement](https://docs.oracle.com/javase/8/docs/api/java/sql/CallableStatement.html)와 MyBatis `statementType="CALLABLE"`에서는 `{call app.check_id(?, ?)}`처럼 한정 이름과 고정된 인자 목록을 대조합니다.

하나의 `CallableStatement`를 반복 실행하면 각 `execute()`에 이르는 입력과 출력 등록을 확인합니다. 각 회차의 모든 인자를 다시 설정한 경우 순번·타입·출력 scale을 대조합니다. 이전 회차의 `INOUT` 결과에 의존하면 검토 대상입니다.

승인한 패키지 소속 프로시저와 독립 프로시저 사이에서는 소유자·패키지·호출명을 매핑합니다. 반환 결과 집합이 없고 양쪽 드라이버의 호출 처리, NULL·오류·부작용이 동등하다고 확인한 경우에만 각 스냅샷의 `procedureContracts` 배열에 같은 `contractId`를 등록하세요.

같은 한정 이름을 가진 오버로드는 모든 선언을 스냅샷에 포함하세요. 기본 인자와 가변 인자가 없음을 확인한 뒤 각 `procedures` 행에 `"fixedArity":true`를 지정하고, 각 `SPECIFIC_NAME`에 서로 다른 `arity`와 `contractId`를 등록합니다.

같은 인자 수로 여러 선언이 일치하거나 승인이 빠지면 변환을 보류합니다. 다음 예에서 이름과 `SPECIFIC_NAME`은 해당 스냅샷의 `procedures`에 맞추며 카탈로그가 있으면 `PROCEDURE_CAT`도 지정합니다.

```json
{"PROCEDURE_SCHEM":"app","PROCEDURE_NAME":"check_id","SPECIFIC_NAME":"check_id_1","contractId":"check_id","evaluation":"JDBC_CALL","arity":2}
```

입력은 setter, 출력은 `registerOutParameter`와 getter, INOUT은 두 계약을 모두 확인합니다.

MyBatis에서는 `#{status,mode=OUT,javaType=java.lang.Integer,jdbcType=INTEGER,typeHandler=org.apache.ibatis.type.IntegerTypeHandler}`처럼 모드와 타입을 명시합니다. 출력 인자와 생성 키에는 독립된 쓰기 위치가 필요합니다.

예를 들어 `result`와 `result.code`는 한쪽을 쓰면 다른 쪽이 바뀔 수 있어 `MAPPER_OUTPUT_PATH_CONFLICT`로 보고합니다. JSM은 프로시저를 호출하거나 생성하지 않습니다.

OUT을 읽을 때는 등록한 JDBC 타입과 수신 타입을 맞추세요. 예를 들어 `INTEGER`로 등록한 두 번째 출력은 `Integer value = s.getObject(2, Integer.class);`처럼 받으면 NULL을 보존할 수 있습니다.

기본형으로 읽는 경우에는 해당 출력 조회 직후에 `s.wasNull()`을 확인하세요. `Integer`를 반환하는 메서드에서 `int n = s.getInt(2); return s.wasNull() ? null : n;`처럼 직전에 읽은 값을 사용하세요.

두 문장 사이에 다른 슬롯을 읽거나 `n`을 다시 대입하면 그 값의 NULL 여부를 보장할 수 없습니다. 복원한 값을 다른 지역 변수에 복사해도 산술식이나 기본형 대입 전에 NULL을 검사하세요.

Spring `RowMapper`가 NULL을 반환할 수 있다면 `queryForObject`의 결과도 `int` 대신 `Integer`처럼 NULL을 받을 수 있는 타입으로 선언하세요.

프로시저의 여러 출력값을 DTO나 record 생성자로 전달할 때 같은 `CallableStatement`의 `execute()` 이후에 읽는 값인지, 슬롯별 등록 타입과 `getObject`의 타입, 생성자 인자 순서가 일치하는지 확인합니다.

MyBatis에서 변경 가능한 Map의 `data` 키에 `Map.of(...)`를 넣으면 `data.amount`에 값을 쓰는 OUT·INOUT 또는 생성 키는 검토 대상입니다. 같은 Map의 다른 키에는 이 제한을 적용하지 않습니다.

</details>

<details>
<summary>숫자·날짜 인자와 시간대</summary>

`DECIMAL` OUT 및 INOUT에서는 원본과 대상의 정밀도와 소수 자릿수가 같아야 합니다. 예를 들어 소수 둘째 자리까지 반환하는 두 번째 인자는 Java에서 `s.registerOutParameter(2, java.sql.Types.DECIMAL, 2)`로 등록하고 `s.getBigDecimal(2)`로 읽습니다.

MyBatis의 대응 표기는 `#{amount,mode=OUT,javaType=java.math.BigDecimal,jdbcType=DECIMAL,numericScale=2,typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler}`입니다.

[JDBC 출력 등록](https://docs.oracle.com/javase/8/docs/api/java/sql/CallableStatement.html)

Oracle 19c의 `CALL`에 전달된 숫자 식은 일반 조회문과 구분합니다. 예를 들어 `CALL app.pay(CAST(12.30 AS DECIMAL(5,2)))`는 양쪽 프로시저의 승인된 IN 계약과 값 범위를 대조합니다. 인자에 `FROM SYS.DUAL`이나 임시 별칭을 추가하지 않습니다.

네이티브 호출에서 `CALL app.pay(12, NULL)`은 두 번째 인자에 SQL NULL을 전달합니다. `CALL app.pay(12)`에서만 두 번째 인자의 기본값을 확인합니다. 명시적 NULL은 양쪽 서명에서 해당 IN 인자가 NULL을 허용해야 합니다. 진단의 `PROCEDURE_ARGUMENT(2)`는 두 번째 인자를 뜻합니다.

PostgreSQL 16과 SQL Server 2022 간 단일 서명의 네이티브 프로시저에서 뒤쪽 IN 인자를 생략하려면 양쪽 `procedureContracts`에 `"trailingDefaultContracts":["fee.base","fee.tax"]`처럼 기본값 계약 ID를 선언 순서대로 지정합니다.

`arity`는 전체 인자 수입니다. 실제로 생략한 인자의 ID와 타입, NULL 및 평가 계약이 양쪽에서 일치해야 합니다. 기본값 자체를 SQL에 삽입하지 않습니다. NULL 상수는 `"trailingDefaultNullability":["NOT_NULL","NULL_ONLY"]`처럼 계약 ID별로 지정하세요.

이 배열을 생략하면 모두 NULL이 아닌 상수로 간주합니다. NULL 상수는 NULL을 허용한 인자에만 지정할 수 있습니다.

날짜와 시간대 없는 타임스탬프 IN·OUT·INOUT 인자는 양쪽 `procedureContracts`에 같은 `"civilRange":{"min":"2000-01-01","max":"2030-12-31"}` 형태로 허용 범위를 지정합니다.

JDBC와 MyBatis 호출에서는 모든 호출자의 날짜 범위와 소수 초 자릿수가 선언에 맞아야 합니다. 확인된 NULL 입력은 인자 선언이 허용해야 합니다.

JDBC 출력은 `DATE`를 `s.getObject(2, java.time.LocalDate.class)`로, 시간대 없는 `TIMESTAMP`를 `s.getObject(2, java.time.LocalDateTime.class)`로 읽습니다.

MyBatis에서는 각각 `LocalDateTypeHandler`와 `LocalDateTimeTypeHandler`를 사용하세요. 양쪽의 소수 초 자릿수가 다르거나 시간대 제거가 필요하면 원문을 유지합니다.

[PostgreSQL](https://www.postgresql.org/docs/16/datatype-numeric.html)과 [SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/data-types/float-and-real-transact-sql?view=sql-server-ver16) 사이에서는 `FLOAT(p)`의 유효 비트 수를 확인하고 리터럴, 컬럼, JDBC 바인드의 전체 값 범위가 정확하게 표현되는지 대조합니다.

예를 들어 `CAST(0.5 AS FLOAT4)`는 SQL Server에서 `CAST(0.5 AS REAL)`로 바꿀 수 있습니다. `0.1`처럼 반올림이 필요한 값과 음의 0은 검토 대상으로 남깁니다. NULL을 원시 타입으로 읽을 때는 `wasNull()` 처리도 확인합니다.

</details>

<details>
<summary>프로시저 계약과 인자 범위</summary>

[PostgreSQL BOOLEAN](https://www.postgresql.org/docs/16/datatype-boolean.html)과 [SQL Server BIT](https://learn.microsoft.com/en-us/sql/t-sql/data-types/bit-transact-sql?view=sql-server-ver16)의 명시적 결과 CAST는 `TRUE`와 `1`, `FALSE`와 `0`, `NULL`과 `NULL`을 양방향으로 대조합니다.

예를 들어 `CAST(TRUE AS BOOLEAN) AS flag`는 `CAST(1 AS BIT) AS flag`로 바뀝니다. NULL 가능성이 있는 JDBC `getBoolean` 결과는 `wasNull()`로 구분하세요. PostgreSQL의 비트 문자열 `BIT`에는 이 규칙을 적용하지 않습니다.

부동소수점 `CAST`에서 `FLOAT_SIGNED_ZERO_REQUIRED`는 음의 0의 부호, `FLOAT_NONFINITE_CONTRACT_REQUIRED`는 NaN·무한대의 의미를 확인해야 한다는 뜻입니다. 비교와 정렬, 표시 형식, 예외, JDBC 반환 동작을 대조하세요. JSM은 이러한 값을 0이나 NULL로 바꾸지 않습니다.

SQL Server의 [금액](https://learn.microsoft.com/en-us/sql/t-sql/data-types/money-and-smallmoney-transact-sql?view=sql-server-ver16)과 [BIT](https://learn.microsoft.com/en-us/sql/t-sql/data-types/bit-transact-sql?view=sql-server-ver16)를 외부 `DECIMAL`로 변환하는 식은 중간 범위도 검사합니다.

`CAST(CAST(12.50 AS SMALLMONEY) AS DECIMAL(12,2))`를 PostgreSQL로 옮기면 안쪽 타입만 `NUMERIC(10,4)`로 바뀝니다. 금액의 소수 4자리와 상하한, BIT의 0과 1을 벗어나는 입력에는 이 규칙을 적용하지 않습니다.

반올림·절삭 식에서 자릿수를 바인딩으로 전달하면 원본 위치와 JDBC 순번을 유지합니다.

예를 들어 PostgreSQL의 `pg_catalog.trunc(CAST(12.34 AS DECIMAL(6,2)), ?)`에 `setInt(1, 1)`을 사용하고 바깥쪽 반환 타입을 `DECIMAL(6,1)`로 지정하면 SQL Server에서는 `ROUND(CAST(12.34 AS DECIMAL(6,2)), ?, 1)`로 표현합니다.

자릿수가 NULL이거나 호출마다 달라지면 `ROUNDING_BIND_SCALE_REQUIRED` 사유를 확인하세요.

숫자 IN·INOUT 인자에 업무상 제한이 있으면 양쪽 `procedureContracts` 항목에 같은 `"numericArguments":{"1":[1,3],"2":{"min":0,"max":99.99}}`를 지정합니다. 번호는 1부터 시작합니다.

첫 번째 인자는 1 또는 3만, 두 번째 인자는 선언된 소수 자릿수 안에서 0부터 99.99까지 허용합니다. NULL 허용 여부는 별도로 확인합니다. 생략할 두 번째 IN 인자의 기본값이 4로 확인되면 양쪽의 같은 계약에 `"numericArgumentDefaults":{"2":4}`도 추가합니다.

후행 기본값 계약 ID와 실제 값이 일치해야 합니다. 범위를 증명할 수 없으면 해당 호출을 검토 대상으로 남깁니다.

SQL 파일에서 직접 호출할 때는 양쪽 `procedureContracts`에 같은 계약 ID와 `"evaluation":"NATIVE_CALL"`을 지정합니다. 서버에서 실행할 때의 트랜잭션, 오류 및 부작용이 같고 결과 집합이 없는 호출에만 승인하세요. `JDBC_CALL` 승인은 드라이버 호출에만 적용합니다.

기준 버전에서 한정 이름과 고정 인자를 확인하고, 예를 들어 `CALL app.pay(12.30);`을 SQL Server의 `EXEC app.pay_row 12.30;`으로 매핑합니다. 인자 없는 호출과 양쪽 선언 범위에 들어가는 음수를 포함한 정수·고정소수점 IN 리터럴을 처리합니다.

문자열 IN은 양쪽의 문자 보존 계약과 길이 단위가 일치할 때 작은따옴표로 감싼 비어 있지 않은 문자열을 지원합니다. `CALL app.save('한''글  ');`의 연속된 작은따옴표는 한 문자로 세고 끝 공백은 그대로 유지합니다. 타입이 없는 `NULL`은 검토 대상으로 남습니다.

`named-bind` 형식으로 선언한 정수 파라미터는 양쪽 IN 인자가 NULL을 허용하고 JDBC 타입과 입력 범위가 모두 맞을 때 원래 표기로 유지합니다. 예를 들어 JDBC `INTEGER`의 전체 범위를 `MEDIUMINT`로 전달할 수 없습니다.

`PROCEDURE_INTEGER_INPUT_REQUIRED`가 표시되면 부호와 호출별 값 범위를 확인하세요. `CAST(@{request.id} AS DECIMAL(12,2))`처럼 인자 식 안의 이름도 해당 파일의 파라미터 설정으로 확인합니다.

PostgreSQL·MySQL·MariaDB의 `CALL`에서 `CAST(12.30 AS DECIMAL(5,2))`처럼 입력 타입을 명시한 독립 숫자 식은 양쪽의 선언과 값 범위를 대조합니다. 중첩된 함수는 일반 SQL과 같은 규칙으로 인자 내부만 변경하고 대상 호출을 다시 분석합니다.

SQL Server `EXEC`에 식을 전달해야 하거나 외부 변수·조회·동적 실행이 필요하면 원문을 유지합니다.

네이티브 `CALL`의 복합 인자와 매핑 함수의 `CASE` 인자는 각 분기의 반환 타입·정밀도·NULL 허용 여부를 받는 쪽의 선언과 대조합니다. 비활성 분기도 타입 결정에 포함됩니다. `PROCEDURE_ARGUMENT(2)`는 두 번째 인자를 뜻합니다. 호출문 안의 주석과 구분자를 유지하고, 인자 경계가 불분명하면 호출문을 보존합니다.

</details>

<details>
<summary>문자열 길이와 매퍼 바인딩</summary>

JDBC 프로시저의 문자열 IN·OUT·INOUT에는 양쪽 `procedureContracts`에 `"characterDomain":"NONEMPTY_PRESERVE_SPACES"`와 일치하는 길이 단위 및 문자셋 근거가 필요합니다.

MyBatis에서는 `#{name,mode=IN,javaType=java.lang.String,jdbcType=VARCHAR,typeHandler=org.apache.ibatis.type.StringTypeHandler}`로 선언합니다. 입력은 모든 호출자의 문자 수와 바이트 수를 대조하고 후행 공백도 길이에 포함합니다.

출력은 양쪽의 선언 길이와 길이 단위, NULL 허용 여부가 같아야 합니다. Java에서는 `s.registerOutParameter(2, java.sql.Types.VARCHAR)`로 등록하고 `s.getString(2)`로 읽습니다.

MyBatis에서는 같은 문자열 핸들러에 `mode=OUT` 또는 `mode=INOUT`을 지정하세요. INOUT은 입력과 출력 조건을 모두 충족해야 합니다.

`REFERENCE_INPUT_CONFLICT`가 표시되면 같은 호출의 인자 별칭, Map 키와 DTO 속성 중 어느 경로가 중복되는지 확인한 뒤 호출부와 매퍼를 함께 재분석하세요.

매퍼 결과에서 `java.util.Date`는 시간대 없는 밀리초 이하 정밀도(소수 초 최대 3자리), MyBatis `java.math.BigInteger`는 정수임이 입증된 값, 숫자의 `boolean` 변환은 0과 1의 범위를 확인한다. 정규 Java 클래스명은 대소문자를 구분한다.

JDBC와 매퍼의 `float`·`double` 수신은 정수·고정소수점 결과의 전체 값 범위 또는 모든 후보가 해당 이진 부동소수점 타입에 손실 없이 표현되는지 검증합니다.

MyBatis에서 고정소수점 입력은 `#{amount,javaType=java.math.BigDecimal,jdbcType=DECIMAL,typeHandler=org.apache.ibatis.type.BigDecimalTypeHandler}`처럼 지정합니다.

iBATIS의 인라인 선언은 `#amount,javaType=java.math.BigDecimal,jdbcType=DECIMAL,handler=com.ibatis.sqlmap.engine.type.BigDecimalTypeHandler#`를 사용합니다.

MyBatis의 `param1`, `param2`를 확인할 때는 `RowBounds`와 `ResultHandler`를 제외하고 명시한 `@Param` 이름과의 충돌을 먼저 확인하세요. 일반 조회의 명시적 `CAST`와 프로시저의 `IN` 인자에서 모든 호출의 입력 폭을 대조합니다.

예를 들어 `123.4`와 `7.89`에는 정수부 3자리와 소수부 2자리가 필요합니다. `PROCEDURE_DECIMAL_INPUT_REQUIRED`가 나오면 매퍼와 Java 호출부를 같은 분석 범위에 포함하고 양쪽 선언의 정밀도와 소수 자릿수를 확인하세요.

`BIND_OPTIONS_CONFLICT`가 나오면 바인딩 안의 중복 옵션, 빈 값과 잘못된 `=` 표기를 확인하세요. MyBatis `jdbcType`은 `INTEGER`처럼 프레임워크의 열거형 이름과 대소문자가 같아야 합니다.

`OUT`과 `INOUT`은 호출문에서만 사용하며 `numericScale`은 `DECIMAL`·`NUMERIC` 출력의 소수 자릿수입니다. 입력 타입을 확정할 수 없으면 `MYBATIS_BIND_UNRESOLVED` 또는 `IBATIS_BIND_UNRESOLVED`로 흐름에 표시합니다.

호출부의 타입과 `jdbcType`, 프레임워크별 핸들러 선언을 함께 확인하세요.

Java 호출자가 같은 Map 키에 `17L`을 넣으면 `IntegerTypeHandler`가 기대하는 `Integer`와 충돌합니다. `BIND_HANDLER_TYPE_CONFLICT`는 호출자와 매퍼의 위치를 표시합니다. JSON의 `producerType`과 `expectedType`에서 두 타입을 확인하세요.

같은 XML에서도 참조를 공유하지 않는 다른 statement는 별도로 계획합니다. `<where>`와 `<trim>`의 분기별 후보는 XML을 다시 읽어 프레임워크가 생성하는 SQL을 대조합니다.

</details>

<details>
<summary>정렬·순위·조인 조건</summary>

숫자 정렬 키는 반환 순번(`ORDER BY 1`), 고유한 별칭(`ORDER BY total`), 조회한 한정 컬럼(`ORDER BY q.n`)으로 지정할 수 있습니다.

MySQL에서 NULL을 허용하는 숫자 컬럼의 `ORDER BY 1 DESC`를 Oracle로 옮기면 `ORDER BY 1 DESC NULLS LAST`가 필요합니다. 뒤의 주석과 나머지 정렬 키는 원래 위치에 유지됩니다.

[Oracle SELECT](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html) · [MySQL NULL 정렬](https://dev.mysql.com/doc/refman/8.0/en/working-with-null.html)

[Tibero 7.2.2 SQL 참조 안내서](https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf)에서는 오름차순일 때 분석 함수의 `OVER (ORDER BY …)`는 NULL을 앞에, 최종 `ORDER BY`는 뒤에 둡니다.

내림차순은 각각 반대입니다. 윈도 정렬의 기본값을 특정할 수 없는 버전에서는 NULL을 허용하는 키에 `NULLS FIRST` 또는 `NULLS LAST`를 명시하세요.

대상 DB에서 NULL 위치를 직접 지정할 수 없으면 JSM은 원래 정렬식 앞에 NULL 순서를 결정하는 `CASE`를 추가할 수 있습니다. 예를 들어 두 숫자 열이 모두 NULL을 허용할 때 `a + b`는 한쪽만 NULL이어도 결과가 NULL이므로 `a IS NULL OR b IS NULL`을 확인합니다.

`COALESCE(a, b)`는 양쪽 모두 NULL인 경우만 해당하므로 `a IS NULL AND b IS NULL`을 확인합니다. `COALESCE(a, b) + c`는 `(a IS NULL AND b IS NULL) OR c IS NULL`로 두 조건의 범위를 유지합니다.

원본 열과 평가 조건을 확인할 수 없으면 식을 복제하지 않고 검토 사유를 표시합니다.

MySQL·MariaDB·SQL Server에서 NULL 위치를 명시해야 할 때 일반 조회의 한정 열이나 직접 조회한 열의 별칭은 `ORDER BY CASE WHEN a.n IS NULL THEN 1 ELSE 0 END, a.n`처럼 보정할 수 있습니다. `DISTINCT`와 그룹 집계, 출처가 모호한 정렬 식에는 이 보정을 적용하지 않습니다.

`RANK`와 `DENSE_RANK`는 파티션이 없고 동점이 없다는 근거가 있을 때 전체 결과의 정렬 키로 사용할 수 있습니다. `ROW_NUMBER`도 파티션마다 다시 시작하면 순번만으로 전체 행을 식별할 수 없습니다.

CTE나 파생 테이블에서 먼저 일부 행을 선택하고 바깥 쿼리에서 다시 페이지를 나누면 각 단계에 정렬 근거가 필요합니다. 예를 들어 기본키가 `(tenant_id, order_id)`라면 두 컬럼을 모두 반환하고 각 단계에서 두 키로 정렬하세요. 입력 컬럼과 다른 값을 같은 이름으로 반환하면 고유한 별칭을 사용하세요.

조인의 `ON` 조건과 반환 컬럼은 해당 테이블과 별칭의 범위에서 해석합니다. 왼쪽 조인의 오른쪽 컬럼에는 원본 선언이 `NOT NULL`이어도 일치하지 않은 행에서 NULL이 올 수 있습니다. 정렬을 검증할 때 이 NULL을 포함합니다.

[PostgreSQL 테이블 표현식](https://www.postgresql.org/docs/16/queries-table-expressions.html) · [Oracle 조인](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Joins.html)

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 4. CLI 명령

[상황별 명령 복사하기](#상황별-명령-복사하기) · [단축어 표](#명령어와-옵션-단축어) · [변환 옵션과 기본값](#변환-옵션과-기본값) · [파일 선택과 인코딩](#파일-선택과-인코딩) · [적용과 출력](#적용과-출력)

전체 명령은 `java -jar jsm.jar -h`, 변환 명령의 상세 옵션은 `java -jar jsm.jar c -h`로 확인하세요.

| 원하는 작업 | 명령 | 단축형 |
| --- | --- | --- |
| [미리보기 또는 원본 변환](#작업에-맞는-명령-선택) | `convert` | `c` |
| [위험 요소만 분석](#분석과-버전-지정-예제) | `analyze` | `a` |
| [경로와 실행 환경 점검](#실행-확인이-필요할-때) | `doctor` | `d` |
| [기본 설정 파일 만들기](#설정-파일로-반복-실행하기) | `init-config` | `i` |
| [저장한 계획 검사](#저장-계획-정적-검증) | `verify` | `v` |
| [저장한 계획 적용](#9-적용-및-복구) | `apply` | `ap` |
| [원본 복구](#원본으로-되돌리기) | `recover` | `rec` |
| [보고서 비교](#보고서-비교) | `compare` | `cmp` |
| [DB별 규칙 조회](#규칙-조회) | `dialects` | `ls` |
| [규칙 ID로 설명 찾기](#규칙-조회) | `explain` | `e` |

<details>
<summary>명령별 필수 입력과 도움말</summary>

| 명령 | 용도 / 입력 |
| --- | --- |
| `analyze` | source/from/to, 원본 분석·위험 평가 |
| `convert` | source/from/to 또는 stdin/from/to, 계획 생성 및 정적 검증 |
| `verify` | `--plan` + 필요 시 `--config`, 저장 계획의 오프라인 재검증 |
| `apply`, `ap` | `-p`, `--plan`으로 소스 적용 |
| `recover`, `rec` | `-j`, `--journal`로 이번 작업을 복구 |
| `doctor` | `-s/--source` 반복, `-C/--config`, `-o/--output`, `-F/--format text,json`, `-q/--quiet` 선택. 파일을 만들지 않고 실행 환경과 경로를 점검합니다. |
| `dialects` | 지원 DB, 선택 `--from`/`--to` 조합 카탈로그 |
| `explain` | `--rule <id>` 의미 규칙과 전제 |
| `init-config` | `--output <new-file>` 기존 파일과 연결 경로를 피해서 새 기본 설정 생성 |
| `compare` | `--baseline <report.json> --current <report.json> [--history <report.json>]` 분석 간 비교 |

`-h`와 `--help`는 주요 명령을 사용 빈도 순으로 표시합니다. `c -h`와 `convert --help`는 같은 명령의 입력 조건, 옵션·기본값 및 실행 예제를 표시합니다. `-V`와 `--version`은 JAR 버전을 표시합니다.

</details>

### 명령어와 옵션 단축어

| 단축형 | 전체형 | 단축형 | 전체형 |
| --- | --- | --- | --- |
| `c` | `convert` | `a` | `analyze` |
| `ls` | `dialects` | `d` | `doctor` |
| `i` | `init-config` | `e` | `explain` |
| `cmp` | `compare` | `-b` / `-c` / `-H` | `--baseline` / `--current` / `--history` |
| `-V` | `--version` | | |
| `v` | `verify` | `-p` | `--plan` |
| `ap` | `apply` | `rec` | `recover` |
| `-s` | `--source` | `-o` | `--output` |
| `-f` | `--from` | `-t` | `--to` |
| `-C` | `--config` | `-F` | `--format` |
| `-i` | `--stdin` | `-n` | `--dry-run` |
| `-q` | `--quiet` | `-h` | `--help` |
| `-A` | `--apply` | `-v` | `--verbose` |

<details>
<summary>표준입력으로 SQL 한 문장 분석하기</summary>

PowerShell과 Linux 셸에서 아래 단축형과 전체형은 같은 표준입력 SQL을 분석합니다. 따옴표로 감싼 별칭과 주석 본문이 어떻게 보존되는지 결과의 `sql`에서 확인할 수 있습니다.

**단축형으로 실행**

```shell
echo 'SELECT CAST(7 AS BIGINT) AS [OrderId] /* 업무 ID */' | java -jar jsm.jar c -i -f sqlserver -t postgresql -F json --include-sql-text
```

**전체 이름으로 실행 · 위와 같은 동작입니다.**

```shell
echo 'SELECT CAST(7 AS BIGINT) AS [OrderId] /* 업무 ID */' | java -jar jsm.jar convert --stdin --from sqlserver --to postgresql --format json --include-sql-text
```

Windows PowerShell 5.1에서 한글 표준입력을 사용할 때는 먼저 `$OutputEncoding = [Text.UTF8Encoding]::new($false)`를 실행합니다. 파일 입력에서는 `--encoding`으로 원본 인코딩을 지정할 수 있습니다.

</details>

### 상황별 명령 복사하기

아래 예제는 모두 **원본을 유지하는 미리보기**입니다. 원하는 제목을 펼쳐 한 줄을 복사하세요. 경로와 DB를 바꾸고, 원본에 바로 반영하려는 경우에만 맨 끝에 ` -A`를 붙이세요.

<details>
<summary>특정 폴더 제외</summary>

`project` 아래의 `vendor` 폴더를 제외합니다. 다른 폴더를 빼려면 `vendor`만 바꾸세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql --exclude "**/vendor/**"
```

</details>

<details>
<summary>SQL과 XML만 선택</summary>

기본 확장자 목록을 `sql,xml`로 교체합니다. 파일 종류를 추가하려면 다음 예제를 사용하세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql --extensions sql,xml
```

</details>

<details>
<summary>사내 쿼리 파일 추가</summary>

기존 파일 종류를 유지하면서 `.custom`도 읽습니다. 확장자는 점 없이 적으세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql --add-extensions custom
```

</details>

<details>
<summary>공통 폴더는 참조만 하기</summary>

`project`가 작업 대상입니다. `shared`는 적용할 때도 수정하지 않습니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -r "shared"
```

</details>

<details>
<summary>한글이 깨지는 파일 읽기</summary>

파일의 실제 인코딩이 MS949일 때 사용하세요. 인코딩이 다른 파일이 섞여 있다면 [파일별 YAML 설정](#파일-탐색부터-보고서까지-설정하는-예제)을 사용하세요.

```shell
java -jar jsm.jar c -s "project/legacy.sql" -f oracle -t postgresql -e MS949
```

</details>

<details>
<summary>보고서 위치 지정</summary>

`reports/orders`를 아직 존재하지 않는 새 결과 폴더로 바꾸세요. 원본 SQL은 그대로 둡니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -o "reports/orders"
```

</details>

<details>
<summary>변경 전후 차이 저장</summary>

새 폴더에 원문이 포함된 패치를 저장합니다. 민감한 SQL이 있다면 공유하지 마세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql --preview-diff -o "reports/review"
```

</details>

<details>
<summary>진행 상황 자세히 보기</summary>

상세 진행 내역을 표시합니다. 병렬 처리 수는 예시로 4개까지 허용합니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql --verbose --threads 4
```

</details>

<details>
<summary>자동화용 JSON 받기</summary>

진행 표시를 끄고 표준 출력으로 JSON을 받습니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -q -F json
```

</details>

[설정 파일 재사용](#설정-파일로-반복-실행하기) · [계획 검증](#저장-계획-정적-검증) · [계획 적용](#9-적용-및-복구) · [복구](#원본으로-되돌리기)

### 변환 옵션과 기본값

파일을 변환할 때는 `-s`로 경로, `-f`로 원본 DB, `-t`로 대상 DB를 지정합니다. 기본 동작은 미리보기입니다. 원본을 바꾸려면 `-A`를 추가하세요.

[파일 선택과 인코딩](#파일-선택과-인코딩) · [적용과 출력](#적용과-출력) · [YAML 설정 예제](#파일-탐색부터-보고서까지-설정하는-예제)

| 옵션 | 동작 |
| --- | --- |
| `--source`, `--from`, `--to` | 입력 경로 및 DB ID |
| `--from-version`, `--to-version` | 버전 프로필. 기본 `unspecified`. Tibero의 `SYS.DUAL` 단일 행 조회는 실제 사용 버전을 지정해야 합니다. |
| `--from-recursion-limit`, `--to-recursion-limit` | 확인된 MySQL·MariaDB 세션 반복 한도. 양의 정수이며 생략 시 미확정 |

#### 파일 선택과 인코딩

| 옵션 | 동작 |
| --- | --- |
| `--extensions` | 확장자 목록 교체 · `--extensions sql,xml` |
| `--add-extensions` | 기존 목록에 추가 · `--add-extensions custom` |
| `--include` / `--exclude` | 작업 폴더 기준으로 선택 · 제외 우선 |
| `-r`, `--reference-root` | 읽기 전용 파일 또는 폴더. 경로별 반복 지정 |
| `-e`, `--encoding` | 전역 입력 문자셋. 기본 `auto`. 파일별 규칙이 우선하며 서로 다른 문자셋 규칙이 겹치면 해당 파일에 진단 표시 |
| `--schema-source`, `--schema-target` | 로컬 DDL 또는 스키마 JSON |
| `-C`, `--config` | YAML 파일 지정. 같은 옵션은 CLI 값 우선 |
| `-G`, `--show-config` | 작업 파일을 탐색하지 않고 설정만 확인 |
| `--threads` | 동시에 처리할 작업 수의 상한 지정 |

<details>
<summary>확장자 우선순위·제외 규칙·설정 조회·메모리 제한</summary>

`--extensions sql,xml`은 YAML에서 추가한 항목을 포함해 이전 목록 전체를 교체합니다. `--add-extensions custom`은 현재 목록에 추가합니다. 두 옵션을 함께 쓰면 교체 후 추가합니다. 점 없이 영문·숫자·밑줄·하이픈을 사용하며 대소문자를 구분하지 않습니다.

루트 기준 glob. 제외가 우선합니다. 기본 제외 폴더를 직접 추가해도 상위 루트에서 지정한 제외 규칙은 유지합니다. JSM 전용 이름인 `write-<UUID>`, `.<UUID>.part`, `application-<UUID>.json`, `verification-<UUID>.json`, `recovery-<UUID>.json`은 입력에서 제외됩니다.

`analyze`와 `convert`에서 기본값과 적용 설정 조회. SQL 입력·탐색·적용 없이 종료하며 경로와 매핑은 개수 또는 지정 여부만 표시한다. `java -jar jsm.jar analyze -G` 또는 `java -jar jsm.jar convert --show-config --config migration.yml --threads 2 --format json`

병렬 처리 수 상한. 대기 중이거나 처리 중인 파일의 크기 합이 JVM 최대 힙의 1/64을 넘으면 다음 파일 투입을 늦춥니다. 이 기준보다 큰 파일은 단독 처리하며 `max-file-bytes`는 별도로 적용합니다.

</details>

#### 적용과 출력

| 옵션 | 동작 |
| --- | --- |
| `--output` | 새 작업 폴더 또는 명령별 출력 파일 |
| `-n`, `--dry-run` / `-A`, `--apply` | `convert`의 미리보기(기본) 또는 명시적 적용. 한 가지를 지정하세요 |
| `--plan`, `--journal` | 기존 작업의 계획·복구 기록 경로 |
| `--allow-partial`, `--allow-dirty` | 적용 요청에서만 명시 허용 |
| `--preview-diff` | 원문 포함 로컬 patch 출력, 민감정보 주의 |
| `--stdin`, `--include-sql-text` | UTF-8 표준입력, 명시 SQL 텍스트 출력 동의 |
| `--format text` / `--format json` | 사람이 읽는 요약 또는 UTF-8 JSON |
| `-q`, `--quiet` | 일반 진행 표시와 텍스트 요약 숨김. 오류와 기계 판독 결과 유지 |
| `-v`, `--verbose` | 세부 작업과 진행 상황을 표준오류에 표시 |
| `--no-color` | 모든 명령과 도움말을 단색으로 표시합니다. `java -jar jsm.jar c --no-color -h` |

<details>
<summary>진행률과 JSON 출력 읽기</summary>

탐색 단계는 발견 파일 수를, 분석 단계는 완료/대상 파일·SQL 수와 결과별 건수를 표시합니다. 변경 후보는 정적 검증을 통과한 계획입니다. 전체 파일 수가 확인된 뒤에만 파일 완료율을 계산합니다. 모든 입력의 SQL 개수가 확정되면 SQL 처리율도 따로 표시합니다.

Java에서는 `MigrationProgress.sqlPercent()`로 확인하며 분모가 미확정이거나 0이면 `-1`입니다. ETA는 완료 파일이 있고 분석 시간이 1초 이상일 때 관측한 평균 속도로 계산한 분석 단계의 추정치입니다. SQL 단위는 스크립트의 문장, 매퍼 선언 또는 정적으로 확인한 Java SQL 호출입니다.

파싱 경계·탐색 범위가 불확실하면 해당 총수는 미정입니다. 준비된 분석 결과로 적용하면 분석 건수를 유지하고 적용·결과 정리 두 단계가 표시됩니다. 복구는 복구·결과 정리 두 단계이며 SQL 총수는 표시하지 않습니다. 폭이 좁은 터미널에서는 진행률, 작업 파일, 결과 건수를 3초마다 번갈아 표시합니다.

터미널에서는 같은 줄을 갱신하며 리다이렉션 시 단계 전환과 주기적 상태를 줄 단위로 기록합니다. `-F json > result.json`으로 결과만 저장할 수 있습니다.

`--format json`은 결과 하나만 UTF-8 표준출력으로 보냅니다. 진행 표시와 오류 안내는 표준오류로 분리합니다. 작업 시작 전 입력 오류도 `exitCode`, `failureStage`, `code`, `help`로 확인할 수 있습니다. 표준입력의 UTF-8 오류는 종료코드 2, 파일 크기 한도 초과는 3입니다.

</details>

<details>
<summary>PowerShell에서 SQL 파일을 표준입력으로 보내기</summary>

`--stdin`은 경로 지정 및 적용과 함께 사용할 수 없습니다. SQL 원문 출력은 명시 동의가 필요합니다. 예시:

**PowerShell에서 UTF-8 파일을 표준입력으로 보내기 · 출력에 SQL 원문이 포함됩니다.**

```powershell
Get-Content -Raw -Encoding UTF8 query.sql | java -jar jsm.jar convert --stdin --from oracle --to postgresql --format json --include-sql-text
```

</details>

### 규칙 조회

**Oracle → PostgreSQL 변환 규칙 조회**

```shell
java -jar jsm.jar dialects --from oracle --to postgresql
```

**지원 DB 목록을 JSON으로 조회**

```shell
java -jar jsm.jar ls -F json
```

**보고서의 규칙 ID로 상세 설명 조회**

```shell
java -jar jsm.jar explain --rule function.first-non-null --format json
```

<details>
<summary>문자 인코딩과 규칙별 검증 근거</summary>

PowerShell에서 한글을 전달할 때는 표준입력 인코딩을 UTF-8로 설정하세요. 파일 경로 모드에서는 콘솔 인코딩과 관계없이 파일 charset을 직접 처리합니다.

규칙 설명은 `java -jar jsm.jar e -r function.first-non-null`로 확인합니다. JSON의 `inputDomains`는 의미 분석에 쓰이는 입력 역할, `resultDomain`은 보존해야 할 결과, `lossRisks`는 손실 위험을 나타냅니다.

입력 기호 `?`는 선택, `+`는 하나 이상, `*`는 0개 이상입니다. `candidateDirections`는 이 규칙이 적용될 수 있는 방향입니다. 실제 적용 여부는 버전과 입력 계약을 대조해 결정합니다. Java API의 `session.explain(ruleId)`는 목록을 공백 구분 문자열로 제공합니다.

변환 계획에서 사용한 규칙은 Java의 `MigrationResult.getRuleEvidence()`와 JSON 보고서의 `rules`에서 확인합니다. 각 규칙의 `plannedDirections`에는 실제 변경 구간에 연결된 원본과 대상의 DB·버전이 표시됩니다.

`observedProductions`는 그 방향에서 규칙이 적용된 문장에 나타난 버전 판정 대상 구문입니다. 예를 들어 `INSTR`의 두 인자 호출은 `SEARCH_INSTR`, 시작 위치까지 지정하면 `SEARCH_INSTR_START`, 발생 순번도 지정하면 `SEARCH_INSTR_OCCURRENCE`로 표시됩니다.

변환 후보에서 사용한 `LOCATE`는 원본 관찰 항목에 추가되지 않습니다. 버전 진단 그룹이 `_UNKNOWN`으로 끝나면 서버 세부 버전과 호환 모드를 확인하세요. `_FORBIDDEN`이면 해당 버전에서 지원하는 다른 구문을 검토하세요.

예를 들어 MySQL의 정렬을 함께 쓰는 `WITH ROLLUP`은 `8.0`만 지정하면 패치 버전이 필요하고 `8.0.11`이면 최소 버전 `8.0.12`에 미달합니다. 예를 들어 `||`만 사용한 문장에는 `CONCAT_FUNCTION`이 표시되지 않습니다.

`profileChecks`에는 규칙의 다른 대안과 함께 해당 방향에서 그 규칙을 사용한 문장의 전체 외부 조인, 문자열 집계, 시간 차이, 숫자 최댓값·최솟값 및 NULLIF 등 분석한 연산의 버전 조건도 함께 표시됩니다. 일반 JOIN만 있는 문장에 FULL OUTER JOIN 조건을 추가하지 않습니다.

파일과 매퍼 문장의 원본 설정이 다르면 문장 설정이 우선합니다. 같은 DB·버전이라도 세션이나 문자열 해석 설정이 다르면 별도 방향 근거로 표시합니다. `sourceContext`와 `targetContext`는 각 `DialectProfile.contextId()`와 대조할 수 있는 해시이며 세션 원문을 포함하지 않습니다.

JSON의 `assessments`와 `remediations`에도 두 식별자가 표시됩니다. HTML·XLSX의 검토 항목과 이전 우선순위에서 원본 설정 ID와 대상 설정 ID를 확인할 수 있습니다. 같은 오류라도 적용된 세션 설정이 다르면 해결 안내가 분리됩니다.

버전 조건이 있는 구문은 `profileChecks`에서 원본과 대상의 판정을 따로 확인합니다. `plan.json`의 `statementFeatures`는 같은 순번의 `entries`에서 관찰한 구문입니다.

예를 들어 `EXCEPT ALL`은 `EXCEPT_KEYWORD`와 `SET_ALL`을 기록하며 `UNION ALL`에는 `SET_ALL`을 붙이지 않습니다. 이 정보는 계획 단계의 정적 근거이며 DB 실행 결과는 포함하지 않습니다. 검증 시 구문 목록과 진단 그룹, 해결 안내를 다시 대조합니다.

규칙 버전이 달라지면 같은 입력으로 계획을 다시 생성하세요.

`java -jar jsm.jar e -r query.row-limit`으로 일반 FETCH와 동점 행을 포함하는 FETCH의 버전 조건을 구분해 확인합니다. 구문별 조건이 등록된 규칙은 JSON의 `productionVersions`에 구문명과 DB별 조건을 제공합니다.

`>=`는 서버 버전 하한, `BASELINE`은 기준 버전 계열, `PROFILE`은 이 구문에 별도 버전 하한이 없음을 뜻합니다. SQL Server의 버전 번호는 서버 주 버전입니다. Java API의 `session.explain(ruleId)`에서는 이 항목을 JSON 문자열로 반환합니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 5. YAML 및 기본값

### 설정 파일로 반복 실행하기

매번 같은 폴더와 DB를 사용한다면 `jsm.jar` 옆에 `migration.yml`을 UTF-8로 저장하세요. 아래에서 경로와 DB 이름만 바꾸면 됩니다.

```yaml
source:
  path: "project"
migration:
  from: oracle
  to: postgresql
```

**원본을 유지하고 미리보기**

```shell
java -jar jsm.jar c -C migration.yml
```

**원본에 바로 적용하기** · 위 미리보기와 별개로 한 번만 실행하세요.

```shell
java -jar jsm.jar c -C migration.yml -A
```

**현재 설정만 확인하기** · 파일을 변환하지 않습니다.

```shell
java -jar jsm.jar convert --config migration.yml --show-config
```

**전체 설정 양식 만들기** · 처음부터 세부 옵션을 편집할 때 선택하세요. 기존 설정을 덮어쓰지 않도록 새 파일 이름을 사용합니다.

```shell
java -jar jsm.jar init-config --output migration-full.yml
```

### 설정 우선순위와 DB별 조건

<details>
<summary>설정 우선순위와 DB별 식별자 길이</summary>

Tibero는 [테이블·열 이름의 128자 상한](https://technet.tmax.co.kr/upload/download/online/tibero/pver-20240502-000002/tibero_admin/chapter_04.html)을 인용부호를 해제한 실제 이름으로 확인합니다. 반환 별칭과 함수 이름은 각 용도의 제한을 따릅니다.

Oracle 일반 객체명은 원본 또는 대상의 실제 서버 버전과 `COMPATIBLE`이 모두 12.2 이상일 때 각 이름을 최대 128바이트까지 처리합니다.

예를 들어 Oracle 19c의 설정이 일치하면 `migration` 아래에 `to-version: '19c'`와 `to-session: {compatibility-mode: '19.0.0', charset: AL32UTF8}`을 지정합니다. 원본은 `from-version`과 `from-session`을 사용합니다.

호환성 근거가 없거나 긴 다국어 이름의 UTF-8 폭을 확인할 수 없으면 30바이트를 초과한 이름을 보류합니다.

[Oracle 식별자 규칙](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Database-Object-Names-and-Qualifiers.html)

기본값 < YAML < 명시 CLI/API 입력 순이며 목록은 명시적으로 교체/추가합니다. UTF-8 YAML 문서 한 개에 최대 1,048,576 코드 포인트와 중첩 32단계를 허용합니다. 정의되지 않은 키, 중복 키, 별칭, 위험 태그, 잘못된 타입 및 안전 정책 해제는 오류입니다. 기본값을 쓰려면 키를 생략하세요.

`migration.schema-source`와 `migration.schema-target` 외에 값을 비우거나 `null`을 지정하면 `YAML_NULL_NOT_ALLOWED`가 표시됩니다. 경로 값은 실행 디렉터리 기준으로 해석합니다. 루트 기준 glob은 소스 루트에 상대적입니다.

</details>

### 파일 탐색부터 보고서까지 설정하는 예제

이전 설정에서 `OFFLINE_ONLY`가 표시되면 DB 접속·실행 옵션과 인증정보를 제거하세요. 로컬 DDL 또는 스키마 JSON을 `--schema-source`와 `--schema-target`으로 지정하고 저장한 계획은 `verify -p`로 검증합니다.

필요한 경우 `java -jar jsm.jar init-config --output migration.yml`로 기본 설정 파일을 생성하거나 아래 내용을 `migration.yml`로 저장합니다. 예제의 경로, DB 및 버전은 실제 환경에 맞게 변경합니다. 별도 YAML 파일 없이 CLI만으로도 기본 실행이 가능합니다.

<details>
<summary>전체 migration.yml 복사하기</summary>

```yaml
source:
  path: .
  add-extensions: [qry, query, custom]
  include: ['**/*']
  exclude: ['**/vendor/**']
  reference-roots: []
  encoding: UTF-8
  encodings:
    - glob: '**/legacy/*.properties'
      encoding: ISO-8859-1
  formats:
    - glob: '**/*.qry'
      format: sql
    - glob: '**/queries.yaml'
      format: yaml
      key-paths: ['queries.*.sql']
    - glob: '**/queries.properties'
      format: properties
      key-paths: ['queries.*']
    - glob: '**/*.custom'
      format: blocks
      start-delimiter: 'BEGIN_QUERY'
      end-delimiter: 'END_QUERY'
migration:
  from: oracle
  to: postgresql
  from-version: '19c'
  to-version: '16'
  schema-source: null
  schema-target: null
  java-sql-only-edits: true
  preserve-result-contract: true
  preserve-comments: true
  preserve-format: true
  preserve-parameter-contract: true
  preserve-identifier-case: true
apply:
  enabled: false
  allow-partial: false
  allow-dirty: false
  backup: true
report:
  directory: .jsm/migration
  formats: [html, xlsx, json]
  include-sql-text: false
limits:
  threads: 4
  max-files: 100000
  max-file-bytes: 16777216
  max-depth: 128
  max-parse-depth: 256
  max-variants: 256
  statement-timeout-seconds: 30
```

</details>

### 설정 항목

<details>
<summary>작업 경로와 파일 형식</summary>

| 설정 | 기본 / 의미 |
| --- | --- |
| source.path | 필수 작업 경로. 파일·폴더 문자열 또는 그 목록 |
| source.include / exclude | 전체 후보 / 기본 안전 제외 + 사용자 제외 |
| source.add-extensions | 빈 목록, 추가 확장자 |
| source.reference-roots | 빈 목록, 읽기 전용 참조 |
| source.encoding / encodings | UTF-8 fallback / 파일별 `{glob, encoding}` 목록 |
| source.formats | 자동 인식 및 선언형 `{glob, format, key-paths, start-delimiter, end-delimiter, include-delimiter, fragment-ids, line-comments, parameter-style}` |
| source.mapper-collection-bounds | 비어 있음. 매퍼의 한정된 문장 ID와 컬렉션 경로별 최대 항목 수 |
| source.mapper-database-ids | 비어 있음. 한정된 매퍼 문장의 원본·대상 런타임 선택 ID |
| source.mybatis-dtd | 기본은 원문 유지. `https`를 지정하면 MyBatis 표준 매퍼·설정 DTD의 HTTP 주소를 HTTPS로 변경 |
| source.parameter-styles | 빈 매핑, 사용자 이름별 prefix/suffix/kind 및 선택 escape/types |

</details>

<details>
<summary>DB 버전·세션·매핑</summary>

| 설정 | 기본 / 의미 |
| --- | --- |
| migration.from / to | 필수 DB ID |
| migration.from-version / to-version | unspecified |
| migration.from-recursion-limit / to-recursion-limit | 미확정. MySQL·MariaDB의 실제 세션 값 사용 |
| migration.transaction-scope | 미확정. `script`는 양쪽에서 스크립트가 트랜잭션 경계를 소유함을 확인 |
| migration.from-text-width / to-text-width | 미확정. 실제 UTF-8 실행 경로와 선언 길이 단위가 확인된 경우 `utf8-code-points` 또는 `utf8-bytes` |
| migration.from-session / to-session | 원본·대상 세션의 기대값. 기본은 빈 맵이며 모든 값은 문자열 |
| migration.from-string-backslash / to-string-backslash | 일반 작은따옴표 안의 역슬래시 해석. `unknown`(기본), `literal`, `escape` |
| migration.from-gregorian-week-start / to-gregorian-week-start | 미확정. Oracle·Tibero 세션의 `NLS_CALENDAR`가 그레고리력일 때 요일 번호 1에 해당하는 영문 요일 |
| source.profiles | 기본은 빈 목록. glob과 from을 지정하고 from-version, from-session, schema를 선택합니다. 겹치는 프로필의 충돌은 차단합니다. |
| migration.schema-source / schema-target | null, 선택 스키마 정보 |
| migration.schema-mapping / table-mapping / column-mapping | 빈 매핑, 구조적으로 해석하는 원본→대상 이름 |
| migration.rule-files | 빈 목록, 로컬 선언형 의미 규칙 |
| migration.java-context | auto, 제공된 Java 소스 문맥 활용 |
| migration.java-sql-only-edits 및 preserve-* | true 고정, 비SQL 소스·결과 계약·주석·포맷·bind·case 보존 |

</details>

<details>
<summary>적용과 보고서</summary>

| 설정 | 기본 / 의미 |
| --- | --- |
| apply.enabled | 기본 false. true는 명시적 `convert --apply` 또는 `apply` 명령과 함께만 허용합니다. 점검·검증·복구와 같은 설정을 공유할 때는 false로 유지하세요. |
| apply.allow-partial / allow-dirty | 기본 false. 허용하려면 해당 적용 명령에서 직접 옵션을 지정합니다. |
| apply.backup | true 고정 |
| report.directory | .jsm/runs/<run-id> |
| report.formats | 기본 `[html, xlsx, json]`. `csv`를 추가하면 `report.csv`에 계획(`PLAN`)과 검토 항목(`ISSUES`)을 별도 행으로 기록합니다. UTF-8 BOM과 CRLF를 사용하고 수식으로 해석될 수 있는 셀에는 작은따옴표를 붙입니다. |
| report.include-sql-text | false |

</details>

### 문자열과 바인딩 경계

일반 작은따옴표 문자열에서 역슬래시를 문자 그대로 읽으면 `literal`, 다음 문자의 이스케이프로 읽으면 `escape`입니다. 실행 세션에서 확인한 값만 지정하세요. `unknown`이면 해석에 따라 문장 경계가 달라질 수 있는 입력을 보호합니다. 이 설정은 DB의 세션 값을 변경하지 않습니다.

| 실행 환경 | `literal` | `escape` |
|---|---|---|
| [MySQL](https://dev.mysql.com/doc/refman/8.4/en/string-literals.html) · [MariaDB](https://mariadb.com/docs/server/server-management/variables-and-modes/sql_mode) | `NO_BACKSLASH_ESCAPES` 사용 | 해당 모드 해제 |
| [PostgreSQL](https://www.postgresql.org/docs/16/sql-syntax-lexical.html) | `standard_conforming_strings=on` | `standard_conforming_strings=off` |

<details>
<summary>문자열 이스케이프와 PostgreSQL 설정</summary>

```yaml
source:
  path: [./app]
migration:
  from: mysql
  from-string-backslash: escape
  to: postgresql
  to-string-backslash: literal
```

PostgreSQL `U&` 문자열의 기본 이스케이프는 `standard_conforming_strings=on`이 확인된 경우 네 자리 및 `+` 뒤 여섯 자리 코드를 해석합니다. 반환 폭과 문자 집합이 맞는 경우에만 일반 문자열로 변환합니다. 사용자 지정 `UESCAPE` 문자열과 `U&` 식별자는 원문을 유지하고 검토합니다.

세션 변경 함수명은 사용자 지정 이스케이프까지 확인합니다.

[PostgreSQL의 standard_conforming_strings](https://www.postgresql.org/docs/16/runtime-config-compatible.html)는 `escape-mode: "on"`이면 일반 문자열의 역슬래시를 문자 그대로, `"off"`이면 이스케이프로 해석합니다.

`E'...'`는 항상 이스케이프 문법을 따릅니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/sql-mode.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-structure/sql-language-structure/string-literals)의 `compatibility-mode`에는 실제 세션의 전체 SQL 모드를 입력하세요.

`NO_BACKSLASH_ESCAPES`가 있으면 역슬래시는 일반 문자입니다. 이 모드가 없고 모든 항목을 해석할 수 있으면 이스케이프로 처리합니다. 전체 SQL 모드를 확인할 수 있고 `ANSI_QUOTES`와 `ANSI`가 모두 없을 때만 큰따옴표 안의 값을 문자열로 처리합니다.

예를 들어 `"A'B"`는 작은따옴표를 쓰는 대상에서 `'A''B'`가 됩니다. `ANSI_QUOTES` 또는 `ANSI`가 켜져 있으면 큰따옴표는 식별자 구분자입니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/sql-mode.html)과 [MariaDB](https://mariadb.com/docs/server/server-management/variables-and-modes/sql-mode)의 기준 버전에서 `||`를 문자열 연결로 사용하려면 해당 방향의 전체 모드에 `PIPES_AS_CONCAT` 또는 `ANSI`가 포함되어야 합니다.

원본에서 이 근거가 부족하면 `TEXT_CONCAT_SESSION_REQUIRED`를 확인하세요. 대상에서 연산자를 유지할 수 없으면 NULL과 반환 계약이 일치할 때 `CONCAT`으로 변환합니다. `STRING_ESCAPE_PROFILE_CONFLICT`가 발생하면 같은 방향의 문자열 옵션과 세션 선언이 일치하는지 확인하세요.

</details>

<details>
<summary>시간대·문자셋·세션 설정 예제</summary>

시간대, 문자셋, 검색 경로 등 분석의 전제가 바뀌면 `SESSION_PROFILE_CHANGE`가 표시됩니다. `SESSION_COMMAND`는 변경 명령이고 `SESSION_DEPENDENT`는 그 영향을 받는 후속 SQL입니다. `SESSION_CANDIDATE`는 후보에서 세션 변경 여부가 달라진 경우입니다.

변경 지점에서 스크립트를 나누고 각 구간의 실제 세션 설정으로 다시 분석하세요.

MySQL·MariaDB의 행 주석으로 바꿀 때 MyBatis에서 `#{…}`가 생기거나 iBATIS에서 `#`가 파라미터로 해석될 수 있으면 두 하이픈 뒤에 공백을 둡니다. 예를 들어 `--{account}`는 `-- {account}`로 바뀝니다. 매퍼 전처리 후에도 주석 범위와 바인딩이 유지되는지 확인합니다.

기준 버전의 `compatibility-mode`와 수집한 `sql_mode`를 비교할 때 조합 모드 이름과 해당 DB가 함께 표시하는 옵션을 확인합니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/sql-mode.html)의 `ANSI`에는 `ONLY_FULL_GROUP_BY`가 포함되며, [MariaDB](https://mariadb.com/docs/server/server-management/variables-and-modes/sql-mode)의 `TRADITIONAL`에는 `NO_AUTO_CREATE_USER`가 포함됩니다.

별도로 지정한 옵션도 일치해야 합니다.

[MySQL 8.4](https://dev.mysql.com/doc/refman/8.4/en/comments.html)에서 `/*!080413 SET sql_mode='ANSI_QUOTES' */`는 8.4.13 이상에서 실행됩니다. 여섯 번째 숫자 다음에 공백이 없으면 첫 다섯 자리만 버전 조건입니다.

[MySQL 8.0](https://dev.mysql.com/doc/refman/8.0/en/comments.html)과 8.4 사이에서는 `/*!40101*/`처럼 다섯 자리 조건 직후 끝나는 빈 본문의 양쪽 경계를 보존합니다. 실행형 주석과 바깥쪽 SQL에 나뉜 세션 설정도 검사합니다.

버전에 따라 다음 대입 대상이 달라지면 `EXECUTABLE_COMMENT_PROFILE_REQUIRED`가 표시됩니다. 원본 서버의 정확한 패치 버전을 지정해 다시 분석하세요. 스크립트에서 `SET sql_mode`가 실행되면 뒤의 문장이 기존 설정과 다르게 해석될 수 있습니다.

`SQL_MODE_SESSION_CHANGE`가 표시되면 변경 전후를 각각의 실제 세션 설정으로 분석하세요. 서버 버전에 따라 실행될 수 있는 주석 안의 설정도 확인합니다. `SET @saved=@@sql_mode`처럼 설정을 읽어 저장하는 문장은 모드 변경으로 처리하지 않습니다.

파일별로는 `source.profiles`의 해당 항목에 `from-string-backslash`를 지정합니다. Java에서는 `stringBackslashes(DialectProfile.Backslash.ESCAPE, DialectProfile.Backslash.LITERAL)`을 호출합니다.

문자열 경계가 확인되어도 반환값이나 이스케이프 의미를 입증할 수 없으면 원문을 유지합니다.

세션 비교 예시는 다음과 같습니다. 설정은 세션을 변경하지 않습니다. 생략한 항목은 미확정이며 선언한 항목은 정적 계약 검증의 입력으로 사용합니다.

```yaml
migration:
  from: postgresql
  to: mysql
  from-session: {timezone: "UTC", charset: "UTF8"}
  to-session: {timezone: "+00:00", charset: "utf8mb4"}
```

</details>

<details>
<summary>정렬 규칙과 인용 식별자</summary>

개별 원본에는 `source.profiles[].from-session`을 지정합니다. Java API에서는 `MigrationRequest.Builder.sessionProfiles(Map<String,String> source, Map<String,String> target)`을 사용합니다.

허용 키는 `timezone`, `locale`, `charset`, `collation`, `date-format`, `number-format`, `null-mode`, `escape-mode`, `arithmetic-mode`, `error-mode`, `compatibility-mode`, `quoted-identifier`, `group-concat-max-len`, `lower-case-table-names`입니다.

SQL Server의 `collation`에는 대상 데이터베이스의 기본 정렬 규칙을 지정합니다. 예를 들어 `Latin1_General_100_CI_AS`에서는 `orders`와 `Orders`가 동일한 대상에 매핑되는지 검사합니다. 이 설정만으로 원본에서 철자가 다른 객체를 대신 선택하지 않습니다.

[MySQL](https://dev.mysql.com/doc/refman/8.4/en/identifier-case-sensitivity.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-structure/sql-language-structure/identifier-case-sensitivity)는 각 서버의 실제 `lower_case_table_names` 값을 확인하고 `from-session` 또는 `to-session`에 `lower-case-table-names: "1"`처럼 문자열로 지정하세요.

`"0"`은 대소문자를 구분하고 `"1"`과 `"2"`는 ASCII 데이터베이스·테이블 이름의 대소문자를 구분하지 않고 조회합니다. 설정을 생략하면 선언된 철자와 일치하는 이름만 연결합니다. 이 설정은 열 이름과 반환 라벨을 변경하지 않습니다. 서로 다른 원본이 하나의 대상 이름으로 연결되면 두 테이블의 매핑을 확인하세요.

SQL Server에서 큰따옴표를 사용하면 [QUOTED_IDENTIFIER](https://learn.microsoft.com/en-us/sql/t-sql/statements/set-quoted-identifier-transact-sql?view=sql-server-ver16)의 실제 설정을 확인합니다.

`migration` 아래 원본은 `from-session: {quoted-identifier: "ON"}`, 대상은 `to-session: {quoted-identifier: "ON"}`처럼 해당 방향에만 적습니다. YAML에서는 값을 따옴표로 감쌉니다. `"ON"`은 식별자, `"OFF"`는 문자열을 뜻합니다.

설정이 없으면 원본의 큰따옴표는 검토 대상으로 두고 대상에는 대괄호를 사용합니다. 대괄호 안의 `]]`는 이름에 포함된 `]` 한 글자입니다.

</details>

<details>
<summary>함수 모드와 버전별 문법</summary>

[MariaDB의 일반 GROUP BY](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/group-by)는 별도의 정렬이 없으면 그룹 키로 정렬합니다.

이 순서가 결과에 영향을 주면 반환 열 순번과 NULL 위치를 확인해 대상에 `ORDER BY`를 추가합니다. 반대로 정렬을 지정하지 않은 결과를 MariaDB로 옮길 때는 `ORDER BY NULL`로 기본 정렬을 억제합니다.

[MySQL 5.7과 8.0의 차이](https://dev.mysql.com/worklog/task/?id=8693)로 인해 5.7 원본에 정렬 의도가 명확하지 않으면 `GROUPING_ORDER_PROFILE_REQUIRED`를 확인하고 필요한 순서를 명시하세요.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/aggregate-functions.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-functions/aggregate-functions/group_concat)의 `GROUP_CONCAT`에는 실제 세션의 `group_concat_max_len` 값을 바이트 단위 문자열로 설정합니다.

예를 들어 대상 세션의 한도가 4096바이트이면 `migration` 아래에 `to-session: {group-concat-max-len: "4096"}`을 지정합니다. 원본 세션은 `from-session`에 지정합니다. 이 설정은 DB 값을 변경하지 않습니다.

그룹별 행 수, 입력 문자 폭, 구분자를 포함한 결과 길이와 정렬 순서를 확인할 수 있어야 합니다. 구분자를 생략하면 쉼표 한 글자를 사용합니다. 빈 구분자(`SEPARATOR ''`)는 양쪽에서 빈 문자열과 NULL이 구별될 때만 유지합니다. `PRINTABLE_ASCII_KEY`가 확인된 입력은 문자당 1바이트로 계산합니다.

PostgreSQL과 MySQL·MariaDB 사이의 `DISTINCT` 문자열 집계는 입력과 정렬 기준이 같은 열이어야 합니다. 이때 PostgreSQL의 `COLLATE "C"`와 MySQL·MariaDB의 `COLLATE utf8mb4_bin`, 실제 문자셋과 후행 공백이 없는 인쇄 가능 ASCII 값의 근거를 대조합니다.

`migration.from-session`과 `migration.to-session`의 `compatibility-mode`에 실제 SQL 모드 목록을 각각 지정합니다.

[MySQL 정수 산술](https://dev.mysql.com/doc/refman/8.4/en/arithmetic-functions.html)과 [MariaDB 뺄셈](https://mariadb.com/docs/server/reference/sql-structure/operators/arithmetic-operators/subtraction-operator)에서 `NO_UNSIGNED_SUBTRACTION`이 켜져 있으면 부호 없는 정수가 포함된 정수 뺄셈도 부호 있는 결과로 계산합니다.

설정이 미확정이면 중간값이 두 범위에 모두 들어가야 합니다.

SQL Server에서 NULL과 비교하는 쿼리는 [ANSI_NULLS](https://learn.microsoft.com/en-us/sql/t-sql/statements/set-ansi-nulls-transact-sql?view=sql-server-ver17)를 확인합니다.

예를 들어 2016 원본이 ON이면 `from-session: {null-mode: "ON"}`을 사용합니다. 대상 설정은 `to-session`에 지정합니다. 2017 이상은 ON으로 고정되므로 OFF 설정을 거부합니다.

[MySQL 8.4의 예약어 변경](https://dev.mysql.com/doc/refman/8.4/en/keywords.html)은 원본과 대상 버전별로 적용합니다. 예를 들어 8.4에서 `QUALIFY`와 `TABLESAMPLE`을 별칭으로 쓸 때는 인용이 필요합니다. 버전을 생략하면 예약어일 가능성이 있는 이름을 보수적으로 처리합니다.

[MySQL 8.0](https://dev.mysql.com/doc/refman/8.0/en/function-resolution.html)과 [MariaDB 10.11](https://mariadb.com/docs/server/server-management/variables-and-modes/sql_mode#ignore_space)의 `compatibility-mode`에는 실제 세션의 전체 모드 목록을 입력합니다.

실제 목록이 비어 있으면 `compatibility-mode: ""`로 명시합니다. 옵션을 생략하면 설정 미확정으로 처리합니다. IGNORE_SPACE 또는 ANSI가 적용되면 방언별 내장 함수명과 여는 괄호 사이의 공백을 허용하고 해당 이름의 식별자는 예약어로 처리합니다. 주석이 끼어 있으면 별도 검토합니다.

</details>

<details>
<summary>DB별 세션 확인 항목과 JDBC 바인딩</summary>

MariaDB 10.11의 빈 문자열 리터럴과 바인딩은 [SQL_MODE](https://mariadb.com/docs/server/server-management/variables-and-modes/sql_mode)에 따라 해석합니다.

예를 들어 원본 세션의 실제 모드가 두 항목이면 `from-session: {compatibility-mode: "STRICT_TRANS_TABLES,NO_ENGINE_SUBSTITUTION"}`처럼 전체 값을 적습니다. 대상 세션에는 `to-session`을 사용합니다.

`EMPTY_STRING_IS_NULL`이 설정되면 빈 입력과 NULL의 구분이 사라질 수 있습니다. 모드가 누락되거나 의미가 확인되지 않은 경우 원문을 유지합니다. 이 설정으로 이미 저장된 컬럼의 값 범위를 추정하지 않습니다.

| DB | 실제 세션에서 대조하는 항목 |
|---|---|
| [PostgreSQL](https://www.postgresql.org/docs/16/sql-show.html) | timezone, locale(lc_time), charset(client_encoding), date-format(DateStyle), number-format(lc_numeric), escape-mode(standard_conforming_strings) |
| [MySQL](https://dev.mysql.com/doc/refman/8.4/en/server-system-variables.html) · [MariaDB](https://mariadb.com/docs/server/server-management/variables-and-modes/server-system-variables) | timezone, locale(lc_time_names), charset(character_set_connection), collation(collation_connection), compatibility-mode(sql_mode) |
| [Oracle](https://docs.oracle.com/en/database/oracle/oracle-database/19/refrn/NLS_SESSION_PARAMETERS.html) | date-format, number-format(NLS_NUMERIC_CHARACTERS), locale(NLS_DATE_LANGUAGE), collation(NLS_SORT) |
| [SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/functions/language-transact-sql?view=sql-server-ver16) | locale(@@LANGUAGE) |
| Tibero | 위 세션 맵의 선언은 확인 불가로 처리합니다. 요일 기준은 별도 옵션을 사용합니다. |

[pgJDBC PreparedStatement](https://jdbc.postgresql.org/documentation/query/)에서 연산자에 포함된 물음표는 `??`로 표기합니다. 예를 들어 `doc ?? ?`의 마지막 물음표만 바인딩입니다.

[PostgreSQL JSON 경로](https://www.postgresql.org/docs/16/functions-json.html)의 `@?`도 준비문에서는 `@??`로 표기합니다.

MyBatis·iBATIS의 외부 `parameterMap`에는 `??`, `??|`, `??&`, `@??`를 제외한 실제 JDBC 슬롯만 순서대로 선언하세요. 이 표기는 DB 서버에 직접 전달하는 SQL과 구분합니다.

</details>

### 사용자 정의 파라미터

<details>
<summary>바인딩 순서와 사용자 정의 기호</summary>

`BIND_CONTRACT_CHANGED`가 나오면 표시된 `BIND[n]`의 원래 사용 위치와 변환 후 위치를 대조하세요. 예를 들어 `BETWEEN`의 하한과 상한, `IN`의 목록 순번, `CONCAT`과 `||`의 왼쪽·오른쪽 인자는 값이 같아도 서로 바꿀 수 없습니다.

같은 이름의 파라미터를 반복하면 각 위치의 JDBC 타입과 값 범위, NULL 허용 여부가 일치해야 합니다. 예를 들어 `CUSTOM_PARAMETER_REPEAT_CONFLICT`와 함께 `BIND[1] → BIND[3] NULLABILITY`가 표시되면 첫 번째와 세 번째 바인딩에 전달한 NULL 조건을 대조하세요.

순번은 1부터 시작하며 주석이나 문자열 안의 일반 물음표는 세지 않습니다. `BIND_CONTRACT_CHANGED`에 `REPLACE_FIND`와 `REPLACE_WITH`가 함께 표시되면 검색 문자열과 대체 문자열을 전달하는 순서를 확인하세요.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/mysql-commands.html)과 [MariaDB](https://github.com/MariaDB/server/blob/10.11/client/mysql.cc#L355-L394)의 외부 파일 호출, 재접속, 문자셋 변경 명령은 실행하지 않습니다.

명령 이후에는 실제 세션 설정을 확인해 해당 SQL을 별도로 분석하세요. [psql 조건 블록](https://www.postgresql.org/docs/16/app-psql.html)은 분기 순서와 중첩을 검사합니다.

분기 안의 SQL은 실행 여부를 확정할 수 없어 검토 대상으로 표시하고, 블록 뒤의 독립 SQL은 계속 분석합니다.

사용자 정의 쿼리에는 파일 형식별로 파라미터 스타일을 지정합니다. 단일 중괄호는 `@!%^&~=` 중 1~3자를 앞에 붙입니다. 이중 중괄호는 0~3자를 붙일 수 있습니다. 예를 들어 `prefix: "{{"`와 `suffix: "}}"`로 `{{items[0].amount}}`를 인식합니다.

`types`에는 `"items[0].amount": INTEGER`처럼 첨자를 포함한 이름을 그대로 등록하세요. `{{주문[0].금액}}`처럼 한글도 사용할 수 있습니다. 설정과 SQL에 같은 이름을 사용하세요. 대소문자와 유니코드 조합 방식이 다르면 별개로 처리합니다.

첨자에는 ASCII 숫자만 허용하며 식을 실행하지 않습니다. MySQL·MariaDB 스크립트에서 `DELIMITER`가 실제 파라미터의 일부와 겹치면 `CUSTOM_PARAMETER_DELIMITER_CONFLICT`로 해당 위치를 알립니다.

예를 들어 `@{input.id}`를 사용하는 구간에서는 `@`나 `}`를 문장 구분자로 사용하지 마세요. 문자열이나 비활성 주석 안의 표기는 충돌로 처리하지 않습니다.

`@@` 시스템 변수나 PostgreSQL의 `?&` 연산자 내부에서 파라미터 접두사가 시작되면 `CUSTOM_PARAMETER_OPERATOR_CONFLICT`로 위치를 알립니다. 예를 들어 `={`가 접두사일 때 `n>={id}`는 `>=`와 경계가 겹칩니다.

의도한 비교가 `>`이면 `n > ={id}`처럼 경계를 분리하세요. `>=` 비교라면 `n >= ={id}`처럼 연산자를 온전히 남기세요.

</details>

<details>
<summary>사용자 정의 쿼리 파일과 실행 명령</summary>

아래 설정은 `named.qry`의 쿼리 블록에만 적용됩니다. 시작 표식에 `{id}`를 한 번 넣으면 블록별 ID를 읽습니다. 예를 들어 `[{id}]`와 `[/]`는 함께 쓸 수 있습니다. 종료 표식이 `[END]`이면 ID가 END인 시작 표식과 구분할 수 없어 `BLOCK_MARKER_CONFLICT`가 발생합니다.

파라미터 시작 기호와 겹치는 표식은 `BLOCK_PARAMETER_CONFLICT`로 알립니다.

한 블록이나 설정값에 독립적인 조회문이 여러 개 있으면 결과 ID에 순번을 붙입니다. 예를 들어 두 번째 조회는 `orders/2` 또는 `value-1/2`로 표시됩니다. 진단 위치는 원본 파일 기준입니다.

한 블록의 SQL이 잘못되어도 구분자가 명확하면 다음 블록을 분석합니다. 이때 다른 블록에 의존하지 않는 조회만 변경 후보로 남습니다. 대상 방언에서 경계나 ID가 달라지면 파일 전체의 편집을 차단합니다. 미해결 항목이 있으면 기본 적용은 차단됩니다.

```yaml
source:
  parameter-styles:
    company:
      prefix: '@{'
      suffix: '}'
      kind: named-bind
      types:
        account.id: INTEGER
  formats:
    - glob: named.qry
      format: blocks
      start-delimiter: 'BEGIN_QUERY {id}'
      end-delimiter: END_QUERY
      include-delimiter: 'USE_PART {id}'
      fragment-ids: [account_key]
      line-comments:
        '*': '//note'
        history: '%%memo'
      parameter-style: company
migration:
  from: sqlserver
  to: postgresql
```

```sql
BEGIN_QUERY account_key
//note 공통 계정 키
CAST(@{account.id} AS BIGINT) AS [Id]
END_QUERY
BEGIN_QUERY ledger
SELECT
USE_PART account_key
END_QUERY
BEGIN_QUERY history
%%memo 이력 조회
SELECT
USE_PART account_key
END_QUERY
```

**사용자 정의 파일 미리보기**

```shell
java -jar jsm.jar c -s named.qry -C migration.yml
```

**같은 작업의 결과를 JSON으로 받기**

```shell
java -jar jsm.jar convert --source named.qry --config migration.yml --format json
```

</details>

<details>
<summary>Java API 설정과 주석 충돌 처리</summary>

`include-delimiter`와 `fragment-ids`는 함께 지정합니다. 공통 조각이 없는 형식에서는 둘 다 생략하세요. 참조 표식은 영문자로 시작하는 1~64자의 지시어(영문·숫자·밑줄)와 공백 또는 탭, `{id}` 순으로 작성합니다. 두 DB의 예약어와 클라이언트 명령은 지시어로 쓸 수 없습니다.

참조 표식은 별도 한 줄에 쓰며, 같은 파일에서 ID와 대소문자가 일치하는 조각의 본문으로 해당 줄 전체를 대체해 분석합니다. 원본 파일의 참조 표식은 유지합니다. 위 예제에서 두 SELECT가 같은 변경을 요구하면 `account_key` 원문 한 곳에만 변경을 계획합니다. 중첩 참조도 같은 규칙을 따릅니다.

순환, 미선언 참조, 호출별 변경 충돌 또는 조각 경계를 넘는 변경은 관련 그룹을 보호합니다.

```java
java.util.Map<String,String> comments = new java.util.HashMap<>();
comments.put("*", "//note");
comments.put("history", "%%memo");
SourceFormat format = SourceFormat.blocks("named.qry", "BEGIN_QUERY {id}", "END_QUERY")
        .withLineComments(comments)
        .withFragments("USE_PART {id}", java.util.Collections.singletonList("account_key"))
        .withParameterStyle(new ParameterStyle("@{", "}", "named-bind", null,
                java.util.Collections.singletonMap("account.id", java.sql.JDBCType.INTEGER)));
```

`line-comments`는 파일 로더가 SQL을 전달하기 전에 제외하는 한 줄 지시문에 사용합니다. `'*'`는 파일 기본값이며 블록 ID를 지정하면 해당 블록에서는 그 표식만 사용합니다. 표식은 `//`, `%%`, `!!` 중 하나에 영문자 또는 밑줄로 시작하는 이름을 붙입니다.

이름은 영문자·숫자·밑줄·하이픈으로 최대 48자입니다. 들여쓰기 뒤 줄의 첫 단어로 쓰고 공백이나 탭으로 본문과 구분하세요. 문자열이나 DB 주석 안의 표식은 무시합니다. 표식이 실제 연산자 또는 SQL로 실행되는 파일에는 이 설정을 사용하지 마세요.

`named-bind`의 이름·대소문자·반복 순서와 원래 표기를 유지합니다. SQL 문자열과 주석 안의 같은 표기는 그대로 둡니다. SQL 코드에 있는 `substitution`과 escape의 실제 확장 값이 확인되지 않으면 검토 대상으로 표시합니다.

Java API에서는 `SourceFormat.withParameterStyle(ParameterStyle)`로 같은 계약을 지정합니다.

Java API에서 명명 바인딩과 JDBC `?`를 혼합할 때는 `SqlEngine.withParameterStyle(style)`에 이어 `planPrepared` 또는 `planBindings`를 사용합니다. 주석과 문자열을 제외한 모든 표식의 순서대로 JDBC 타입을 전달하세요.

예를 들어 `@{a.id}`, `?`, `@{a.id}` 순서라면 세 위치를 모두 지정해야 합니다. 같은 이름의 타입·값 범위·NULL 가능성이 서로 다르거나 타입을 추론만 한 경우에는 원문을 유지합니다.

</details>

### 자원 제한

| limits 키 | 기본값 |
| --- | ---: |
| threads | 4 |
| max-files | 100000 |
| max-file-bytes | 16777216 (16 MiB). 단일 입력·패치 버퍼는 JVM 최대 힙의 1/8 이내 |
| max-depth | 128 |
| max-parse-depth | 256 |
| max-variants | 256 |
| statement-timeout-seconds | 30 |

<details>
<summary>파일·SQL·매퍼별 제한과 진단 코드</summary>

SQL 한 문장의 원본 파싱과 복합 구문 재시도, 의미 분석, 대상 재파싱 및 독립 검증은 같은 시간 한도를 사용합니다. 다음 독립 문장에는 새 한도가 적용됩니다. 이전 파서의 종료가 지연되면 같은 워커에서 대체 파서를 하나까지 사용합니다. 둘 다 종료 대기 중이면 `SQL_PARSER_WORKER_LIMIT`으로 표시합니다.

시간 제한을 넘긴 문장을 확인한 뒤 해당 파일을 다시 분석하세요. `SQL_PARSE_TIME_LIMIT`이 표시되면 문장 경계를 확인한 뒤 필요한 경우에만 한도를 조정하세요.

`max-files`는 작업 경로와 참조 경로에서 검사하는 파일 수의 합계에 적용합니다. 디렉터리 수는 100,000과 `max-files` 중 큰 값까지 별도로 허용합니다.

`DISCOVERY_FILE_LIMIT`, `DISCOVERY_DIRECTORY_LIMIT`, `SOURCE_PATH_UNREPRESENTABLE`이 발생하면 분석 결과는 확인할 수 있지만 미리보기와 부분 적용을 포함한 파일 변경은 차단됩니다.

매퍼는 문장별로 렌더링, `trim`, 반복, 중간 문자열 결합의 누적 길이를 각각 제한합니다. 각 한도는 `max-file-bytes` 값과 JVM 최대 힙 바이트의 1/32 중 작은 값이며 UTF-16 단위로 계산합니다.

`TEMPLATE_VARIANT_LIMIT`이 발생하면 분기 수와 `include` 반복 횟수도 확인하세요. 파서 문자 배열과 편집 결과 버퍼도 UTF-16 단위당 2바이트로 계산해 각각 최대 힙의 1/8 안에서 생성합니다. 변경이 없는 편집 결과는 원문을 재사용합니다.

파일 분석 워커는 설정값 안에서 JVM 최대 힙 64MiB당 한 개까지 사용하며 최소 한 개로 실행합니다. SQL 문장별 보관 토큰은 최대 500,000개이며 작은 힙에서는 최대 힙 바이트 수를 1,024로 나눈 값까지 허용합니다. `TOKEN_LIMIT` 발생 시 해당 문장의 경계가 명확하면 다음 문장을 계속 분석합니다.

한도에 도달한 입력은 진단 코드로 확인할 수 있습니다. `max-parse-depth`를 높여도 조회·반환식·문자열·값 흐름 분석의 재귀 호출은 합산 256단계로 제한합니다. `PARSE_DEPTH_LIMIT`이 발생하면 해당 위치의 중첩을 확인하세요.

`JAVA_VALUE_FLOW_LIMIT`는 Java 바인딩의 값을 끝까지 추적하지 못한 경우입니다. 날짜·시간 구성 요소를 조합할 때 한 값의 필수 경로는 최대 64개입니다. JDBC와 JPA는 문장별로 분기 처리와 변경된 인자 행 복사에 합산 65,536 작업 단위를 사용합니다.

예를 들어 분기 없이 256개 인자를 매번 변경하면 256개 행까지 복사할 수 있습니다. 같은 인자 행을 그대로 반복 실행하면 복사 비용이 추가되지 않습니다. 표시된 위치에서 변수의 초기값, 재할당, 분기와 별칭을 확인하고 같은 SQL을 사용하는 호출부를 함께 재분석하세요.

여러 파일에서 참조하는 XML 조각은 선언별 변경 한 벌과 호출자 참조를 합쳐 실행당 131,072건까지 보관합니다. 공통 조각 하나에서 호출자를 따라갈 때 최대 65,536개 참조를 확인합니다. 파일 내부 탐색은 파일당, 파일 간 탐색은 실행당 최대 1,048,576개입니다. iBATIS의 직접 참조와 별칭은 별도로 셉니다.

한도를 넘긴 조각과 연결된 변경은 적용하지 않습니다. `REFERENCE_FLOW_LIMIT`이 표시되면 반복되는 매퍼 분기와 공통 조각의 호출 관계를 확인하세요. 한 구문이 수집하는 임시 참조가 131,072건을 넘으면 해당 구문의 참조와 변경 계획을 함께 보류합니다.

XML 문서당 속성과 네임스페이스 선언의 합계 및 텍스트 구간 수는 각각 200,000개로 제한합니다. 속성 URI와 매퍼 최상위 자식·include에 반복되는 네임스페이스의 누적 길이는 UTF-16 기준 4,194,304단위로 제한합니다.

한 문장의 하위 조회와 `*` 확장을 포함해 결과 열이 총 65,536개를 넘으면 `PROJECTION_COLUMN_LIMIT`을 표시합니다. 필요한 열을 명시하거나 독립 조회를 분리하세요. 다음 문장부터 다시 집계합니다. 원본과 변환 후보에는 같은 `max-parse-depth`를 적용합니다.

SQL 블록과 조건부 스크립트는 문장별로 중첩을 계산합니다. `PARSE_DEPTH_LIMIT`이 발생해도 경계가 명확한 다음 문장을 분석합니다. Java 구문은 `JAVA_PARSE_DEPTH_LIMIT`, XML 요소는 `XML_PARSE_DEPTH_LIMIT`으로 구분합니다.

XML은 최대 128단계, 파일당 100,000개 요소로 제한합니다. 문서 구조를 확인할 수 없으면 파일을 보존하고 독립된 파일의 분석을 계속합니다. JSM은 오프라인에서 동작하며 JDBC 드라이버를 로딩하지 않습니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 6. Java API

Java 8 표준 타입과 JSM 자체 요청/결과 타입을 사용합니다. CLI와 동일 서비스로 SQL 문자열, 단일 파일, 프로젝트, 메타데이터, 계획 검증 및 적용·복구 기능을 호출합니다. 외부 parser 및 프레임워크 타입에 의존하지 않습니다.

단독 실행 JAR을 Java 라이브러리로도 사용할 수 있습니다. 배포 JAR을 `jsm.jar`로 저장하고 아래 코드를 같은 폴더에 `ApiExample.java`로 저장하세요. DB 접속이나 대상 프로젝트 빌드 없이 SQL 한 문장을 분석합니다.

<details>
<summary>Java에서 SQL 한 문장 변환하기</summary>

```java
import io.utililabs.jsm.api.Jsm;
import io.utililabs.jsm.api.JsmSession;
import io.utililabs.jsm.api.MigrationRequest;
import io.utililabs.jsm.api.MigrationResult;

public final class ApiExample {
    public static void main(String[] args) throws Exception {
        MigrationRequest request = MigrationRequest.builder()
            .from("sqlserver").to("postgresql")
            .sql("SELECT CAST(7 AS BIGINT) AS [OrderId]").build();
        try (JsmSession session = Jsm.open()) {
            MigrationResult result = session.convert(request);
            if (result.exitCode() == 0) {
                System.out.println(result.getSql());
            } else {
                result.getDiagnostics().forEach(d -> System.err.println(d.code + " " + d.action));
            }
        }
    }
}
```

Windows PowerShell

```powershell
javac -encoding UTF-8 -cp jsm.jar ApiExample.java
java -cp ".;jsm.jar" ApiExample
```

Linux

```bash
javac -encoding UTF-8 -cp jsm.jar ApiExample.java
java -cp ".:jsm.jar" ApiExample
```

예제 출력은 `SELECT CAST(7 AS BIGINT) AS "OrderId"`입니다. 실제 업무 SQL을 처리할 때는 출력에 민감한 정보가 포함될 수 있으므로 원문 출력 범위를 제한하세요.

Gradle 프로젝트에서는 JAR을 `libs/jsm.jar`로 두고 Groovy DSL의 `dependencies` 블록에 `implementation files('libs/jsm.jar')`를 추가할 수 있습니다.

</details>

`io.utililabs.jsm.api.Jsm`의 `open()`으로 실행 서비스 `JsmSession`을 생성합니다. 서비스는 `AutoCloseable`이며 try-with-resources로 종료합니다. 공개 API는 다음 작업을 제공하고 실제 세부 시그니처는 배포 Javadoc의 단일 계약과 일치합니다.

| 서비스 작업 | 요청 및 결과 |
| --- | --- |
| analyze / convert | MigrationRequest → MigrationResult (plan 및 진단) |
| verify | VerifyRequest → VerificationResult |
| apply | ApplyRequest → ApplyResult |
| recover | RecoverRequest → ApplyResult |
| compare | CompareRequest → CompareResult |
| dialects / explain | 지원 카탈로그 및 규칙 정보 |

<details>
<summary>프로젝트 변환과 진행률 수신 코드</summary>

```java
import io.utililabs.jsm.api.Jsm;
import io.utililabs.jsm.api.JsmSession;
import io.utililabs.jsm.api.MigrationRequest;
import io.utililabs.jsm.api.MigrationResult;
import java.nio.file.Paths;

try (JsmSession session = Jsm.open()) {
    MigrationRequest request = MigrationRequest.builder()
        .sources(java.util.Arrays.asList(Paths.get("src"), Paths.get("README.md")))
        .from("oracle").to("postgresql")
        .encoding("**/legacy/*.properties", java.nio.charset.StandardCharsets.ISO_8859_1)
        .progressListener(p -> System.err.printf("%s %d/%d %s%n",
            p.stage, p.completedFiles, p.totalFiles, p.currentFile))
        .build();
    MigrationResult result = session.convert(request);
    java.nio.file.Path run = java.nio.file.Files.createTempDirectory("jsm-plan-");
    java.nio.file.Path plan = run.resolve("plan.json");
    try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(
            plan, java.nio.file.StandardOpenOption.CREATE_NEW)) {
        result.writePlan(out);
    }
    io.utililabs.jsm.api.VerificationResult verified = session.verify(
        new io.utililabs.jsm.api.VerifyRequest(plan, request));
    java.nio.file.Path evidence = run.resolve("verification-" + java.util.UUID.randomUUID() + ".json");
    try (java.io.OutputStream out = java.nio.file.Files.newOutputStream(
            evidence, java.nio.file.StandardOpenOption.CREATE_NEW)) {
        verified.writeVerification(out);
    }
    System.out.println(verified.verification);
}
```

</details>

<details>
<summary>계획 저장과 보고서 출력</summary>

YAML로 시작하려면 `MigrationRequest.Builder builder = io.utililabs.jsm.cli.Configuration.requestBuilder(Paths.get("migration.yml"));`을 사용합니다.

`builder.source(Paths.get("src")).build()`처럼 명시한 값이 YAML보다 우선합니다. 설정 읽기만으로 보고서 파일을 생성하거나 변경을 적용하지 않습니다.

`writePlan`은 `convert` 또는 `prepareApply`로 얻은 파일 변환 계획을 UTF-8 JSON으로 저장합니다. `outputDirectory(run)`을 지정하면 `output`에 정규화된 절대 경로를 기록합니다. 탐색 대상 안의 보고서 폴더는 분석에서 제외되므로 재검증과 적용에도 같은 경로를 지정하세요.

기본 제외 폴더 안이나 분석 범위 밖에서 보고서만 이동하면 입력과 의미 계약을 다시 대조합니다. 저장된 `output`이 상대 경로이거나 `..`을 포함하거나 탐색 제외 범위와 모순되면 `CONFIGURATION`으로 거부합니다. 계획 JSON을 직접 수정하지 말고 현재 출력 위치로 다시 계획을 생성하세요.

`VerificationResult.writeVerification(OutputStream)`과 `ApplyResult.writeStatus(OutputStream)`은 각각 검증 결과와 적용·내보내기·복구 결과를 UTF-8 JSON으로 기록합니다. 스트림은 호출자가 닫습니다. 저장 오류가 발생하면 불완전한 계획을 폐기하세요.

`reportFields(false)`는 보고용 필드를 반환합니다. `source(Path)`는 단일 경로 설정이고 `referenceRoots(Collection<Path>)`는 선택적 읽기 전용 범위입니다. `progressListener(ProgressListener)`는 요청별 직렬 콜백입니다. 콜백을 짧게 유지하세요.

`totalFiles`, `totalSql`, `percent`, `estimatedRemainingMillis`에서 `-1`은 미확정을 뜻합니다. `MigrationResult.progress`에는 분석 종료 시점의 집계가 남습니다.

파일 완료 횟수만 수신하는 기존 `progress(IntConsumer)`도 사용할 수 있습니다.

</details>

<details>
<summary>진행 이벤트·세션·취소 처리</summary>

`progress.filesReconciled`는 중복 제거 후 접수한 파일마다 한 번의 완료와 해당 경로의 결과가 확인되었는지를 나타냅니다. 참조 해석이 끝나면 파일마다 우선순위가 가장 높은 분류 하나를 집계합니다.

실패(`failedFiles`), 바이너리 제외(`excludedFiles`), SQL 경계나 개수 미확정 등 검토 대상(`suspectedFiles`), SQL 포함(`sqlFiles`), 공통 조각·참조·설정(`supportFiles`), SQL 없음(`noSqlFiles`) 순입니다.

대조에 성공하면 여섯 값의 합은 `completedFiles`와 같습니다. 탐색에서 제외한 경로는 `discoveryExclusions`로 분리합니다. 참조 파일의 SQL도 파일 분류에는 반영하며 변환 대상 SQL 수는 `sqlCoverage.identified`로 확인합니다.

진행·취소 콜백에서는 현재 세션의 방언·규칙 정보를 조회할 수 있습니다. 새 분석·검증에는 별도의 유휴 세션을 사용하세요. 콜백이 현재 세션이나 사용 중인 다른 세션을 다시 실행하거나 닫으려 하면 `IllegalStateException`이 발생합니다.

일반 호출자가 세션 순서를 기다리다 인터럽트를 받으면 인터럽트 상태를 유지하고 `InterruptedIOException`을 반환합니다. 요청별로 최대 64개의 진행 상태를 대기시키며, 느린 구독자에게는 중간 상태를 합쳐 최신 누계를 전달합니다. 종료 시 전달을 최대 1초 기다립니다.

리스너 예외와 시간 초과는 `PROGRESS_DELIVERY` 진단과 종료코드 5로 표시됩니다. 파일 및 SQL 처리 건수는 실제 분석 결과를 유지합니다.

`./gradlew javadoc` 또는 Windows의 `gradlew.bat javadoc`으로 생성한 로컬 Java API 문서(`build/docs/javadoc/io/utililabs/jsm/api/package-summary.html`)에서 메서드별 계약을 확인할 수 있습니다.

요청 생성 시 필수값이 없거나 경로·패턴 목록의 원소 타입이 맞지 않으면 `IllegalArgumentException`이 발생합니다. `cancelled`에는 여러 작업 스레드에서 호출할 수 있는 함수를 등록합니다. `true` 반환 또는 `CancellationException`은 취소 요청입니다.

콜백 오류로 세션 작업을 계속할 수 없으면 `IOException`의 `CANCELLATION_SIGNAL_FAILED`를 확인합니다. 개별 분석이나 파일 적용 중 수집된 오류는 결과 진단과 복구 상태를 확인합니다.

직접 SQL은 같은 builder의 `sql(String)`을 사용하고 source와 상호 배타적으로 설정합니다. 요청 및 결과는 불변이며 한 세션의 작업은 순차 실행합니다. 동시 실행은 독립 세션을 사용합니다.

progress listener와 cancellation token은 요청별로 제공되며 작업 중 취소는 소스 보호 절차를 따릅니다. 구조화 진단과 결과 상태를 확인하며 API는 System.exit 또는 전역 stdout을 사용하지 않습니다.

실패 및 설정 오류의 타입·필드·Javadoc과 모든 public overload의 예제는 API 문서에서 확인합니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 7. 로컬 스키마와 계획 검증

SQL 파일만으로 시작할 수 있습니다. 보고서에서 타입이나 객체 정보를 요청하면 필요한 자료를 추가하세요.

| 필요한 정보 | 확인할 곳 |
| --- | --- |
| 테이블 이름과 컬럼 타입 | [스키마 매핑](#스키마테이블컬럼-매핑) |
| 쓰기 대상과 생성 키 | [데이터 변경 SQL](#데이터-변경-sql의-계약) |
| 동적 SQL과 반복 변수 | [공통 SQL](#공통-sql-조각의-속성) · [반복 바인딩](#매퍼-반복-바인딩) |
| 사용자 정의 함수의 인자와 반환값 | [함수 매핑](#사용자-정의-함수-매핑) |

<details>
<summary>로컬 스키마를 제공할 때 확인할 내용</summary>

변환의 기본 입력은 소스 경로와 원본·대상 방언입니다. 명시 컬럼을 직접 조회하는 구문은 스키마 없이 이름과 범위를 대조합니다. 시퀀스만 선언한 DDL은 테이블 목록으로 사용하지 않습니다. `CREATE TABLE IF NOT EXISTS`는 기존 테이블의 구조를 보장하지 않습니다.

이 테이블에 의존하는 일반 뷰와 이를 다시 참조하는 뷰, 인덱스, 열 추가, 객체 주석은 각 선언 위치에 오류가 표시됩니다. 확인되지 않은 인덱스의 키는 유일성 판단에서 제외합니다. 독립 테이블은 계속 분석하며 기본 적용은 차단합니다. 조건부 의존성으로 검토가 필요한 경우 종료 코드는 3입니다.

부분 적용을 명시하면 검증된 독립 변경만 선택됩니다. `SCHEMA_CONDITIONAL_TABLE_REQUIRED`가 나오면 해당 테이블의 실제 생성 DDL이나 스키마 스냅샷으로 다시 분석하세요. 중첩 조회에서 테이블명을 생략하면 바깥쪽 조회에 같은 이름의 컬럼이 있을 수 있으므로 소유 테이블의 별칭을 붙이세요.

여러 관계에 걸친 모호한 컬럼, `SELECT *`의 반환 순서, 타입에 따라 의미가 달라지는 연산은 로컬 근거를 확인합니다. 타입·제약·루틴 또는 반환 계약이 필요한 경우 `--schema-source`, `--schema-target`에 기존 DDL 파일이나 로컬 스키마 JSON을 지정합니다.

접속·드라이버·fixture 실행 설정이 있으면 입력 오류를 반환하므로 해당 설정을 제거한 뒤 로컬 파일 경로를 사용하세요.

</details>

### 테이블에 숫자 컬럼 추가

<details>
<summary>숫자 컬럼 추가 조건</summary>

양쪽의 기존 일반 테이블 DDL을 제공하면 `ALTER TABLE`에서 기본값 없이 NULL을 허용하는 숫자 컬럼과 정확한 상수 기본값이 있는 `NOT NULL` 숫자 컬럼의 이름·순서·타입과 기존 컬럼 충돌을 확인합니다. 기존 컬럼의 타입·NULL·기본값·키 선언도 일치해야 합니다.

[PostgreSQL](https://www.postgresql.org/docs/16/sql-altertable.html), [MySQL](https://dev.mysql.com/doc/refman/8.0/en/alter-table.html), [MariaDB](https://mariadb.com/docs/server/reference/sql-statements/data-definition/alter/alter-table) 사이에서 `ADD` 절을 여러 개 지정하면 선언 순서대로 검증하며, 한 절이라도 충돌하면 문장 전체를 보존합니다.

Oracle과 Tibero의 `ADD (열 정의, 열 정의)`와 SQL Server의 `ADD 열 정의, 열 정의`도 같은 순서로 대조합니다. 대상 문법에 필요한 괄호와 `ADD`·`COLUMN` 토큰만 조정하며, 여러 문장으로 분리하지 않습니다.

PostgreSQL 원본에서는 `ALTER TABLE ONLY`로 상속 대상에 변경을 전파하지 않는 범위를 지정합니다. SQL Server 대상에는 세션 기본값의 영향을 받지 않도록 필요한 `NULL`을 명시합니다.

예를 들어 `ADD amount DECIMAL(8,2) DEFAULT 0.00 NOT NULL`에서는 기존 행에 채울 값과 이후 삽입 시 적용할 기본값을 함께 대조합니다. 반올림이나 범위 손실이 필요한 값, 실행할 때마다 달라지는 식, NULL 허용 컬럼과 기본값을 함께 선언해 기존 행의 값이 달라질 수 있는 경우는 원문을 유지합니다.

</details>

### 스키마·테이블·컬럼 매핑

<details>
<summary>DDL·스냅샷과 세션 정보</summary>

`migration`에 두 스키마 정의와 양쪽의 실제 식별자를 지정합니다. 식별자는 각 DB의 인용 및 대소문자 규칙을 따릅니다. `IDENTIFIER_PROFILE_REQUIRED`가 표시되면 인용 기호를 해제한 이름의 길이와 역할을 확인하세요.

PostgreSQL에서는 UTF-8 바이트 수를, MySQL·MariaDB에서는 객체명과 별칭 각각의 문자 수를 확인합니다. 이름을 임의로 잘라내지 않습니다. 명시 테이블 매핑은 스키마 매핑보다 우선하며 컬럼 매핑의 두 이름은 각각 같은 논리 테이블을 가리켜야 합니다.

`SCHEMA_WRITE_CONFLICT`가 표시되면 변경 대상 DDL이 같은 실행의 검증 근거로 지정된 상태입니다. 검증용 스키마 사본을 작업 경로 밖에 두고 해당 사본을 지정해 계획을 다시 생성하세요.

원본 교체를 확정하거나 결과 폴더를 내보내기 직전에 스키마와 참조 파일을 다시 확인합니다. 스키마 파일 자체나 바로 위 폴더가 분석 도중 교체되면 내용이 같아도 적용을 차단합니다. 스키마의 파일 식별 키가 없는 환경에서는 공개 직전에 해시를 다시 비교합니다.

`SCHEMA_CHANGED`가 표시되면 스키마 파일의 변경 여부를 확인하고 계획을 새로 생성하세요. 작업·참조 폴더에 분석 대상이 추가되면 적용을 중단합니다. 개별 파일로 지정했다면 같은 폴더에 다른 파일을 추가해도 영향을 받지 않습니다.

원본 교체가 확정되면 `.jsm/write-coordination`에 파일 경로·대상 DB·결과 해시로 식별하는 `.result` 기록을 남깁니다. 같은 위치와 내용에 같은 대상 DB로 다시 변경을 시도하면 `TARGET_RESULT_CONFLICT`로 중단합니다.

이미 변환한 파일의 방언을 명시하거나 저널로 복구한 뒤 새 계획을 만드세요. 역방향 작업은 별도 계획으로 처리합니다. `SCHEMA_CHANGED`, `SCHEMA_SNAPSHOT_EXPIRED`, `SOURCE_CHANGED`가 표시되면 작업 결과와 복구 상태를 먼저 확인한 다음 최신 입력으로 계획을 다시 생성하세요.

오프라인 스냅샷의 서버 버전은 표시 문자열 앞부분의 버전과 major, minor를 대조합니다. SQL Server는 제품 연도와 빌드 번호도 대조합니다. 뒤에 붙은 드라이버 버전으로 서버 패치를 확정하지 않습니다. `product`, `version`, `session.*` 값에는 JSON 문자열을 사용하세요.

확인할 수 없는 선택 항목은 `null` 대신 생략하세요. 수집 도구가 `environment`에 `"session.timezone": "UTC"`처럼 세션 근거를 제공하면 파일별 프로필의 같은 항목과 문자열 그대로 비교합니다. 누락된 항목은 세션 설정을 자동으로 채우지 않습니다.

이미 해시가 지정된 수집 결과를 직접 수정하면 무결성 검증에 실패합니다.

JDBC 스냅샷의 `environment`에는 수집 시각과 드라이버가 제공한 카탈로그·스키마가 기록됩니다. `collectedSha256`은 환경, 기본 키를 포함한 수집 구조와 누락 목록을 대조합니다. 사용자 계약은 최상위에 추가하고 수집 필드는 유지하세요.

유효기간을 지정하려면 최상위에 `"validUntil": "2030-01-01T00:00:00Z"`처럼 UTC 만료 시각을 입력합니다. 여러 스냅샷을 사용하면 가장 이른 만료 시각을 검증과 파일 적용에도 사용합니다. 수집 시각이 미래이거나 유효기간이 지났다면 시계를 확인하고 다시 수집하세요.

해시가 없는 기존 입력은 수집 무결성을 확인할 수 없습니다.

</details>

<details>
<summary>기본 스키마와 동의어 지정</summary>

SQL에서 스키마를 생략했다면 원본과 대상의 JDBC 스냅샷에 각각 실제 검색 순서를 지정할 수 있습니다.

예를 들어 `app`을 먼저 검색한 뒤 `shared`를 검색하는 환경에서는 스냅샷 JSON 최상위에 `"relationSearchPath": {"schemas": ["app", "shared"], "complete": true}`를 추가합니다. 이름은 JDBC가 반환한 대소문자를 유지합니다.

MySQL·MariaDB에서 스키마 대신 카탈로그로 수집된 이름은 `TABLE_CAT`을 사용합니다. MySQL·MariaDB 이외의 DB에서는 검색 경로 밖에서 스키마 이름으로 참조하는 테이블까지 한 데이터베이스의 자료로 구성하세요.

검색 순서가 달라질 때는 원본에서 선택한 물리 테이블과 매핑된 대상 테이블을 확인하고 필요한 경우에만 스키마를 명시합니다. 로컬 CTE 이름은 이 대상에서 제외됩니다.

Oracle, SQL Server, Tibero의 로컬 동의어를 실제 테이블로 바꿔 조회하려면 `tables`에 실제 테이블과 아래 동의어 행을 함께 등록합니다. 직접 조회해도 접근 권한과 반환 결과가 같은 경우에만 `LOCAL_EQUIVALENT_SELECT`를 지정하세요.

```json
{
  "TABLE_TYPE": "SYNONYM",
  "TABLE_SCHEM": "app",
  "TABLE_NAME": "legacy_rows",
  "readTarget": {
    "TABLE_SCHEM": "app",
    "TABLE_NAME": "t",
    "access": "LOCAL_EQUIVALENT_SELECT"
  }
}
```

카탈로그를 사용하면 동의어와 `readTarget` 양쪽에 실제 테이블과 같은 `TABLE_CAT`을 지정합니다. 컬럼 순서까지 확인된 동일 스키마 테이블에 직접 연결해야 합니다. 객체 매핑에는 `app.t`를 사용합니다. 공개 동의어·다단계 참조·원격 객체·쓰기·DDL에는 이 설정을 적용하지 않습니다.

`complete`는 세션에서 보이는 모든 후보 객체와 순서를 확인했다는 뜻입니다. 일부 스키마만 수집했거나 임시 객체가 이름을 가릴 수 있다면 이 설정을 생략하고 SQL에 스키마를 명시하세요. 앞선 스키마의 뷰가 동명 테이블을 가리는 경우와 대상에서 다른 객체가 선택되는 경우에는 해당 SQL을 검토하세요.

</details>

<details>
<summary>YAML 매핑과 운영체제별 실행 명령</summary>

```yaml
migration:
  from: sqlserver
  from-version: '2022'
  to: postgresql
  to-version: '16'
  schema-source: schema-source.sql
  schema-target: schema-target.sql
  table-mapping:
    '[App].[Ledger]': finance.entries
  column-mapping:
    '[App].[Ledger].[Amount]': finance.entries.net
```

이 설정은 원본 DDL의 `[App].[Ledger]([Amount] INT NOT NULL)`과 대상 DDL의 `finance.entries(net INT NOT NULL)`을 사용합니다.

`SELECT [Ledger].[Amount] FROM [App].[Ledger]`에서 원래 반환명 `Amount`는 `AS "Amount"`로 보존합니다.

`SELECT a.* FROM [App].[Ledger] AS a`처럼 조회 범위를 한정하면 원본 컬럼 순서와 대상 매핑이 확인된 경우 별표 위치에 대상 컬럼과 원래 반환명을 명시합니다. `SELECT *`도 각 열의 소유 관계와 순서를 확인하면 별표 구간을 같은 방식으로 변경합니다.

`CREATE TABLE`과 기본 키·고유 키, `CREATE INDEX`, `ALTER TABLE … ADD`, `COMMENT`의 객체 참조에도 같은 매핑을 사용합니다. 설명 문자열은 그대로 유지하며 `OUTPUT`과 `RETURNING`에서 이름이 바뀌는 열에는 원래 반환명을 붙입니다.

```sh
echo 'SELECT [Ledger].[Amount] FROM [App].[Ledger]' | java -jar jsm.jar c -i -C migration.yml -F json --include-sql-text
```

```powershell
'SELECT [Ledger].[Amount] FROM [App].[Ledger]' | java -jar jsm.jar convert --stdin --config migration.yml --format json --include-sql-text
```

Java API의 `MigrationRequest.Builder`에서는 `schemaMapping(source, target)`, `tableMapping(source, target)`, `columnMapping(source, target)`을 사용합니다. 파일 적용이나 계획 재검증에도 같은 매핑과 스키마 입력을 제공합니다.

</details>

### 데이터 변경 SQL의 계약

<details>
<summary>트랜잭션과 쓰기 대상 정의</summary>

세션 설정 검토 시 첫 설정의 위치와 자동 커밋·격리 수준·접근 모드·잠금 대기·오류 처리 등 영향 항목을 함께 확인합니다. 트랜잭션 본문에서는 DDL의 커밋 경계, 쓰기의 롤백 범위, 호출 대상의 부작용을 구분합니다. 설정값은 진단에 출력하지 않습니다.

SQL 스크립트가 양쪽에서 단일 세션의 로컬 트랜잭션을 직접 열고 닫는 경우 `migration.transaction-scope: script`를 지정합니다. Java API에서는 `scriptTransactions(true)`를 사용합니다.

실행 전에 활성 트랜잭션과 외부 트랜잭션 관리자가 없고, 암묵적 시작이나 자동 체인·접속 해제 없이 실행할 수 있는 세션인지 확인하세요. 스크립트 본문 효과와 세이브포인트 수명을 함께 검증합니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/implicit-commit.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-statements/transactions/sql-statements-that-cause-an-implicit-commit) 양쪽에서 일반 테이블·뷰·인덱스 생성, 열 추가, 일반 테이블 삭제가 암묵적으로 커밋되면 기존 저장점은 종료됩니다.

임시 테이블에는 이 판단을 적용하지 않습니다. 저장점에는 양쪽 DB에서 예약어가 아닌 영문자로 시작하는 30자 이하의 이름을 사용하세요. 영문자·숫자·밑줄을 사용할 수 있습니다. 예를 들어 `SAVEPOINT preBatch`를 선언했다면 `ROLLBACK TO preBatch`에서도 대소문자를 그대로 유지하세요.

같은 이름은 기존 저장점이 해제된 뒤 다시 선언할 수 있습니다. 활성 저장점에 같은 이름을 다시 쓰면 문장별 검증 정보에 `SAVEPOINT_REPLACE`(교체) 또는 `SAVEPOINT_SHADOW`(이전 저장점 유지)가 표시됩니다.

해제 전 재선언은 [MySQL 8](https://dev.mysql.com/doc/refman/8.0/en/savepoint.html)과 [MariaDB 10.11](https://github.com/MariaDB/server/blob/10.11/sql/transaction.cc) 이상 사이에서 이전 저장점을 교체합니다.

[PostgreSQL](https://www.postgresql.org/docs/16/sql-savepoint.html)은 새 저장점 해제 시 이전 저장점이 다시 보이므로 두 동작이 섞이면 적용을 보류합니다.

PostgreSQL 스크립트의 [END](https://www.postgresql.org/docs/16/sql-end.html)는 커밋, [ABORT](https://www.postgresql.org/docs/16/sql-abort.html)는 전체 롤백으로 해석합니다.

PostgreSQL·MySQL·MariaDB 사이에서 명시한 `AND CHAIN` 뒤에는 새 트랜잭션이 열리며 기존 저장점은 해제됩니다.

[PostgreSQL 세이브포인트 해제](https://www.postgresql.org/docs/16/sql-release-savepoint.html) · [MySQL 트랜잭션](https://dev.mysql.com/doc/refman/8.0/en/commit.html) · [MariaDB 세이브포인트](https://mariadb.com/docs/server/reference/sql-statements/transactions/savepoint) · [SQL Server 트랜잭션 시작](https://learn.microsoft.com/en-us/sql/t-sql/language-elements/begin-transaction-transact-sql)

`SCHEMA_WRITE_KEY_COLLECTION_INCOMPLETE`가 표시되면 양쪽 스냅샷의 `incomplete` 항목에서 기본 키·고유 인덱스 수집 실패를 확인하세요. 일부 키를 확인했더라도 INSERT·UPDATE 및 MERGE의 삽입·갱신 분기는 다른 키의 중복 오류 조건도 확인해야 합니다.

단일 테이블의 숫자 컬럼을 변경하는 `INSERT`, `UPDATE`, `DELETE`를 변환하려면 양쪽 스냅샷에 전체 대상 컬럼과 쓰기 계약이 있어야 합니다. 같은 논리 행과 권한·세션 조건에서 생성 컬럼, 트리거, 추가 제약·정책 또는 외부 부작용 없이 행만 변경하는 테이블은 `PLAIN_ROWS` 계약을 등록할 수 있습니다.

```json
"writeContracts": [
  {
    "TABLE_CAT": null,
    "TABLE_SCHEM": "demo",
    "TABLE_NAME": "ledger",
    "contractId": "ledger_rows",
    "evaluation": "PLAIN_ROWS"
  }
]
```

식별자 세 항목은 각 스냅샷의 `tables` 행에서 가져옵니다. 같은 행 변경으로 확인된 원본과 대상에는 같은 `contractId`를 사용합니다. JSM은 컬럼 순서와 대입식, 변경 조건을 대조합니다. 앞에서 변경한 컬럼을 뒤의 대입식에서 읽거나 대상 버전의 문법과 쓰기 효과가 불확실하면 검토합니다.

</details>

<details>
<summary>Java·JPA·매퍼 호출과 결과 수신</summary>

`JAVA_RECEIVER_TYPE_REQUIRED`가 표시되면 호출 객체의 선언을 확인하세요. 예를 들어 `import java.sql.Connection;`처럼 타입을 명시하면 `java.sql.*`만으로 구분할 수 없는 동명 클래스를 식별할 수 있습니다. 패키지 이름과 같은 이름의 지역·중첩 타입도 확인하세요.

JPA의 `createNativeQuery(sql, Integer.class)`와 `createNativeQuery(sql, "ids")`는 각각 반환 타입과 결과 매핑을 확인합니다. 여러 호출이 같은 SQL 상수를 사용하면 모든 호출의 반환 계약을 대조합니다.

SQL NULL이 가능한 숫자 열은 Java 기본형으로 직접 받을 수 없습니다. JDBC의 `getObject(열, Integer.class)`와 Spring `queryForObject`는 지역 변수에 담은 뒤 기본형으로 변환되는 경로도 확인합니다.

예를 들어 `Integer n`이 NULL일 수 있으면 `int value = n;` 또는 `return n + 1;`에서 예외가 발생할 수 있습니다. 수신 타입과 NULL 검사 위치를 확인하세요.

쿼리 ID를 조건식으로 선택하면 MyBatis·iBATIS·JPA 호출의 가능한 이름을 각각 선언과 연결합니다. 이름 전체를 알 수 없어도 `"acct.find" + key`처럼 앞부분이 확정되면 해당 접두사로 시작하는 선언을 보호합니다. JPA에서는 확인한 영속성 단위 안에서 이 규칙을 적용합니다.

접두사와 이름을 모두 알 수 없으면 같은 범위의 모든 후보가 검토 대상입니다.

JPA의 `createNamedQuery`는 영속성 단위와 쿼리 이름을 함께 사용해 선언을 찾습니다. 정적으로 확인한 실행 시점의 위치 인자 개수와 조회·갱신 방식이 네이티브 선언과 다르면 해당 호출 및 선언을 보호합니다.

반환 클래스를 기본형이나 스칼라 클래스로 지정하면 단일 열의 원본·대상 타입과 NULL 수용 여부를 대조합니다. ORM XML에는 `java.lang.Integer`처럼 패키지를 포함한 클래스명을 사용하세요. 생성자 매핑이 다른 파일의 DTO를 참조하면 해당 Java 파일을 작업 또는 참조 범위에 포함하세요.

`var manager = em`이나 `Class<Integer> result = Integer.class`처럼 같은 블록에서 재대입 없이 전달한 지역 별칭도 추적합니다. 반환 클래스를 확인할 수 없으면 네이티브 쿼리의 변경을 보류합니다. 결과 목록이나 스트림의 후속 호출은 바인딩에 포함하지 않습니다.

Jakarta Persistence 3.2의 `NamedNativeQuery`에 직접 지정한 `columns`, `classes`, `entities`와 ORM XML의 `column-result`, `constructor-result`, `entity-result`는 해당 쿼리 안에서만 해석합니다.

별도 결과 매핑이나 결과 클래스와 함께 선언하면 `JPA_RESULT_CONTRACT_REQUIRED`로 안내합니다.

JPA의 `NamedNativeQuery`와 ORM XML의 `named-native-query`에서 결과 매핑을 지정하면 `SqlResultSetMapping` 또는 `sql-result-set-mapping` 선언과 반환 라벨을 대조합니다.

다른 파일의 매핑은 `META-INF/persistence.xml`과 매핑 파일·관리 클래스를 함께 지정하세요. 명시한 영속성 단위에서 유일한 선언만 연결합니다. 생성자 매핑은 열 선언 순서와 인자 타입을 비교하므로 대상 DTO 또는 레코드의 Java 소스도 분석 범위에 포함하세요.

여러 생성자가 일치하면 열 타입을 명시해 모호성을 해소하세요. `field-result`와 `@FieldResult`는 엔티티 Java 소스의 필드 또는 프로퍼티 이름과 타입을 확인합니다. 프로퍼티 접근은 getter와 setter가 같은 필드의 값을 변형 없이 전달하는지 검사합니다.

ORM XML에서 `access`를 지정하면 해당 속성, 엔티티, 문서 기본값 순으로 확인합니다. 여러 영속성 단위에서 결과 매핑을 공유할 때는 매핑에 사용한 속성의 접근 방식이 일치해야 합니다.

참조 목록에서 `JPA_RESULT_MAPPING`은 쿼리와 매핑 선언을, `JPA_RESULT_RECEIVER`는 매핑 선언과 외부 수신 클래스를 연결합니다. XML에서 짧은 클래스명을 쓰면 매핑의 기본 패키지를 함께 지정하세요. 기본형 인자나 필드는 SQL NULL을 받을 수 없습니다.

매핑을 찾을 수 없거나 선언 충돌, 열 누락, 타입 불일치가 있으면 `JPA_RESULT_CONTRACT_REQUIRED`를 확인하세요.

동적으로 조합하는 매퍼 ID와 JPA 이름 지정 쿼리는 각 분기의 접두사를 확인합니다. 예를 들어 `(flag ? "acct." : "sales.") + key`는 두 접두사에 해당하는 선언을 보호합니다. 접두사를 알 수 없는 분기가 하나라도 있으면 확인된 프레임워크 또는 영속성 단위의 전체 후보를 보호합니다.

MyBatis와 iBATIS의 `resultMap`은 각 동적 분기의 반환 열과 대조합니다. 선언을 다른 파일에 두었다면 해당 파일도 분석 범위 또는 참조 경로에 포함하세요. 중첩 매핑과 생성자 인자의 `columnPrefix`는 상위 접두사와 합칩니다.

MyBatis에서 `columnPrefix="dept_"`와 `notNullColumn="id, name"`을 함께 지정하면 반환 열에 `dept_id`와 `dept_name`이 모두 있어야 합니다. 열 번호와 라벨을 함께 지정하면 같은 열을 가리켜야 합니다.

상속 순환, 누락된 매핑, 사용자 정의 TypeHandler처럼 반환 근거가 부족한 경우 `MAPPER_RESULT_CONTRACT_REQUIRED`가 표시됩니다.

</details>

<details>
<summary>자동 생성 키와 기본값</summary>

`prepareStatement(sql).executeQuery()`처럼 직접 호출한 경우에도 조회와 갱신 방식이 SQL에 맞는지 확인합니다. `PreparedStatement`의 `execute()` 직후 같은 문장에서 `getResultSet()`을 호출하면 해당 실행 시점의 바인딩과 조회 결과를 연결합니다.

`getUpdateCount()`와 `getLargeUpdateCount()`는 갱신 결과로 구분합니다. 문장을 다시 실행하거나 닫은 뒤 이전 결과를 읽으면 자동 변경을 보류합니다. 이 검사는 Java 소스만 읽으며 DB 접속 정보나 드라이버가 필요하지 않습니다.

`executeQuery()` 또는 `getResultSet()` 결과를 지역 `ResultSet`으로 읽는 경우 `next()` 이후 getter의 열 번호(1부터 시작) 또는 고유한 라벨을 대조합니다.

같은 결과 집합에서 `rows.findColumn("qty")`로 번호를 얻어 직접 사용하거나 지역 변수에 저장한 경우도 원래 라벨과 연결합니다.

NULL이 가능한 값을 `getInt` 등으로 읽으면 다음 열을 읽기 전에 `boolean missing = r.wasNull();`처럼 결과를 저장하거나 `if (r.wasNull())`로 분기하세요.

`int n = r.getInt(1);` 직후 `Integer value = r.wasNull() ? null : n;`으로 복원할 수도 있습니다. 반환값을 버리면 NULL과 0을 구분할 수 없습니다.

`getObject(2, Integer.class)`의 결과는 NULL을 유지할 수 있는 `Integer` 또는 `Number`로 받으세요. MyBatis·iBATIS의 결과 매핑에 `jdbcType`을 지정하면 별도 TypeHandler가 없어도 같은 열의 타입과 대조합니다.

형식이 다른 getter, 중복 라벨, 확인할 수 없는 열 번호는 `JDBC_RESULT_READ_CONTRACT_REQUIRED`에서 확인할 수 있습니다.

자동 증가 정수 열 하나가 있는 테이블은 두 스냅샷에서 해당 열의 `IS_AUTOINCREMENT`가 `YES`이고, NOT NULL이며, 별도의 생성식·기본값이 없는지 확인하세요. 다음 예제는 `writeContracts` 배열의 한 항목입니다.

생성 열을 생략하는 단일 행 INSERT가 성공할 때 한 번 할당되고, 양쪽의 동시성·실패 처리·다음 값·증감 폭이 같은 경우에만 사용하세요. 트리거, 외부 쓰기, 순환 또는 할당 한도에 따라 값이 달라질 수 있다면 이 계약을 지정하지 마세요.

```json
{
  "TABLE_NAME": "t",
  "contractId": "ledger_rows",
  "evaluation": "IDENTITY_ROWS",
  "returnedRows": "SUCCESSFUL_STATEMENT",
  "identity": {
    "column": "n",
    "next": 41,
    "increment": 2,
    "allocation": "SUCCESSFUL_SINGLE_ROW",
    "generatedKeys": {
      "request": "COLUMN_NAME",
      "label": "n",
      "jdbcType": "INTEGER",
      "result": "SINGLE_NON_NULL_IDENTITY"
    }
  }
}
```

여러 행을 삽입한다면 양쪽에서 성공한 `VALUES`의 행 순서대로 각 행에 키가 하나씩 연속 할당되는 경우에만 `allocation`에 `SUCCESSFUL_VALUES_IN_ORDER`를 지정하세요. 첫 키와 마지막 키가 각각 열 범위에 들어오는지 검사합니다.

같은 스크립트의 연속 삽입은 테이블별로 누적하고, JDBC·Spring 배치는 실행 횟수와 문장당 삽입 행 수를 함께 계산합니다. `clearBatch()` 이전에 실행되지 않은 행은 제외합니다. 이 설정만으로는 여러 키의 반환 순서가 확인되지 않으므로 다중 행의 생성 키 요청과 변경 행 반환에는 적용하지 않습니다.

`SqlEngine.hasDriverKeyRequest(column)`은 양쪽 스키마에 해당 요청 방식의 근거가 있는지 확인합니다. 기본 키 요청은 `null`, 명시적 열 요청은 실제 열 이름을 전달합니다. 개별 삽입문의 생성 키는 `SqlPlan.verifiesGeneratedKey(column)`으로 별도 확인합니다.

`generatedKeys`는 양쪽 드라이버가 NULL이 아닌 생성 키 한 열, 한 행을 반환한다고 확인한 경우에만 추가합니다.

JDBC의 `new String[]{"n"}`과 MyBatis의 `useGeneratedKeys="true" keyProperty="id" keyColumn="n"`은 `COLUMN_NAME`에 대응합니다.

JDBC의 `Statement.RETURN_GENERATED_KEYS`나 MyBatis에서 `keyColumn`을 생략한 기본 요청에는 `RETURN_GENERATED_KEYS`를 사용하세요. DB와 드라이버별로 실제 반환 label과 JDBC 타입을 확인해야 합니다.

Java에서 `PreparedStatement.getGeneratedKeys()`로 읽을 때는 `next()` 이후 첫 열 또는 확인된 라벨을 사용하세요. 정수 getter의 수신 범위와 MyBatis 호출에서 확인한 `keyProperty` 타입을 생성 키 계약과 대조합니다.

JSM은 스냅샷을 읽어 정적으로 대조하며 DB에서 값을 발급하지 않습니다.

스냅샷에 `HAS_COLUMN_DEFAULT`가 표시된 숫자 컬럼의 기본값이 일반 상수이고 명시적으로 입력한 NULL을 그대로 저장하는 경우, 쓰기 계약에 `"numericDefaults": {"rate": 1.25}`처럼 추가하세요. 선언 값과 컬럼의 정밀도·scale을 대조합니다.

NULL을 허용하는 숫자 열이고 `COLUMN_DEF`에 SQL 리터럴 `NULL`이 확인된 경우에는 `"numericDefaults": {"rate": null}`을 사용합니다. 기본값 정보가 없거나 `HAS_COLUMN_DEFAULT`만 있는 경우에는 NULL로 추정하지 않습니다.

`INSERT`에서 생략한 컬럼과 명시한 `DEFAULT`는 원본·대상에서 각각 해석합니다. 컬럼 목록이 없으면 실제 선언 순서를 사용합니다. `DEFAULT VALUES` 또는 빈 `VALUES ()`는 대상 문법에 따라 각 컬럼의 `DEFAULT`를 지정하는 한 행 삽입으로 표현할 수 있습니다.

[PostgreSQL INSERT](https://www.postgresql.org/docs/16/sql-insert.html) · [MySQL INSERT](https://dev.mysql.com/doc/refman/8.0/en/insert.html) · [SQL Server INSERT](https://learn.microsoft.com/en-us/sql/t-sql/statements/insert-transact-sql?view=sql-server-ver16) · [Oracle INSERT](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/INSERT.html)

문자열과 날짜·시각 기본값은 같은 `writeContracts` 항목 안에서 아래처럼 등록합니다. 각 키는 실제 컬럼 이름입니다.

```json
{
  "numericDefaults": {"rate": 1.25},
  "textDefaults": {"code": "001 "},
  "temporalDefaults": {"opens_at": "08:15:00.001"}
}
```

`COLUMN_DEF`에는 원래 SQL 리터럴이 필요합니다. 예를 들어 PostgreSQL에서 `code`는 `'001 '`, `opens_at`은 `TIME '08:15:00.001'`입니다. VARCHAR의 출력 가능한 ASCII 문자 최대 4,096자까지 확인하고 역슬래시를 제외합니다.

작은따옴표 하나는 SQL에서 두 개로 표기합니다. 날짜·시각은 방언별 표기와 컬럼의 시간 범위·정밀도를 지켜야 합니다. SQL Server 날짜는 `'20240229'`, PostgreSQL 날짜는 `DATE '2024-02-29'`처럼 해당 DB의 리터럴 안쪽 값을 등록합니다.

명시적 SQL NULL은 JSON `null`로 등록합니다. MySQL·MariaDB·SQL Server에서 VARBINARY의 `COLUMN_DEF`가 `0x00FF`이면 `"binaryDefaults": {"payload": "00FF"}`로 지정합니다. 1~256바이트의 짝수 길이 16진수를 사용하며 선행 0도 보존합니다.

한 열의 중복 설정, 함수 호출, 원문이 없는 문자열·시간 기본값은 승인할 수 없습니다.

</details>

<details>
<summary>여러 행 입력과 UPDATE·DELETE</summary>

다중 `VALUES`가 대상 문법에 직접 대응하지 않는 경우에는 안정된 상수와 타입이 확인된 바인딩을 단일 `INSERT … SELECT … UNION ALL`로 표현할 수 있습니다. 고정소수점 열에 넣는 `NULL`은 필요한 경우 원래 표기를 그대로 `CAST`로 감쌉니다. `NULL`은 바인딩 순번을 차지하지 않습니다.

원래 행의 중복, 각 바인딩 위치와 문장 경계를 유지합니다. 숫자 열에 바로 대입하는 `?`는 호출자의 JDBC 타입, NULL 가능성, 값 범위가 모두 확인되어야 합니다.

`VALUES`에서 여러 SELECT로 옮기면서 대입 문맥이 사라지면 정밀도와 소수 자릿수가 확인된 열에 한해 `CAST(? AS NUMBER(4,0))`처럼 대상 타입을 명시합니다. 입력값을 반올림해야 하면 변경하지 않습니다.

PostgreSQL의 `DELETE FROM ledger USING retired WHERE ledger.id = retired.id`는 두 테이블의 타입과 이름을 확인한 뒤 대상 DB에서 상관 `EXISTS`로 표현할 수 있습니다. 여러 `retired` 행이 일치해도 `ledger`의 같은 행은 한 번만 삭제합니다.

PostgreSQL `NUMERIC`의 유한 범위를 스냅샷에서 입증하려면 실제 설치된 `CREATE TABLE` 정의와 유효한 `CHECK`를 `columnDomainDdl` 문자열에 제공합니다. 테이블명, 컬럼, 타입과 NULL 허용 여부는 스냅샷과 일치해야 합니다.

[PostgreSQL DELETE](https://www.postgresql.org/docs/16/sql-delete.html) · [PostgreSQL 수치 타입](https://www.postgresql.org/docs/16/datatype-numeric.html)

문자열과 날짜를 저장할 때는 양쪽 스냅샷의 `columns`에 길이 단위와 `characterDomain` 또는 `civilRange` 근거를 함께 제공합니다. 가변 문자열은 선언한 길이보다 짧아도 공백을 덧붙이지 않습니다. 여러 행 중 하나라도 필수 컬럼에 NULL이 들어갈 수 있거나 허용 범위를 벗어나면 문장 전체를 검토 대상으로 표시합니다.

PostgreSQL과 SQL Server의 `UPDATE … FROM`에서 원천 열을 대입할 때는 대상 행마다 원천 행이 하나로 결정되어야 합니다.

예를 들어 `UPDATE ledger SET amount = s.amount FROM staging s WHERE ledger.id = s.id`에서는 양쪽 스냅샷의 `staging.id`에 고유 키 근거가 필요합니다. 여러 원천이 연결되면 각 복합 키의 모든 열을 확인합니다.

`WHERE s.amount IS NOT NULL`처럼 대입할 값의 범위를 제한하는 조건은 해당 갱신 행에만 적용합니다. `MERGE`에서는 일치한 행의 갱신에 `ON`과 해당 분기 조건을 함께 사용하고, 일치하지 않은 행의 삽입에는 그 삽입 분기의 조건만 사용합니다.

SQL Server 대상 스크립트의 마지막 `MERGE`에 종결자가 없으면 본문 뒤, 끝 주석 앞에 `;`를 추가합니다.

[SQL Server MERGE](https://learn.microsoft.com/en-us/sql/t-sql/statements/merge-transact-sql?view=sql-server-ver16) · [SQL Server UPDATE](https://learn.microsoft.com/en-us/sql/t-sql/queries/update-transact-sql?view=sql-server-ver16)

PostgreSQL `UPDATE … FROM`의 대입 값이 대상 행과 검증된 입력에서만 결정되면, 조인 관계를 상관 `EXISTS`로 표현할 수 있습니다. 양쪽 JDBC 환경에서 일치한 행의 수를 반환함이 확인되면 `writeContracts`에 `"updatedRows": "MATCHED"`를 함께 지정하세요.

호출자가 갱신 건수를 사용하지 않는 경우에는 양쪽에 `"updatedRows": "NOT_CONSUMED"`를 지정할 수 있습니다.

[PostgreSQL UPDATE](https://www.postgresql.org/docs/16/sql-update.html) · [MySQL Connector/J 연결 옵션](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-connection.html)

</details>

<details>
<summary>반환 컬럼·업서트·MERGE</summary>

삽입·갱신한 값을 반환할 때는 모든 행의 대입 범위와 NULL 가능성을 Java 수신 타입과 대조합니다. 삭제 전 행이나 충돌 분기에 따라 값이 달라지는 열에는 대입식의 범위를 적용하지 않습니다. `RETURNING`과 `OUTPUT`의 컬럼 별칭은 `AS` 사용 여부와 기존 간격을 유지합니다.

두 구문을 바꿀 때 삽입·갱신은 변경 후 행, 삭제는 변경 전 행의 컬럼 순서·레이블·타입을 확인합니다. SQL Server의 `OUTPUT`은 오류로 롤백된 문장에서도 행을 반환할 수 있습니다.

애플리케이션이 성공한 문장의 행만 소비한다는 근거가 있으면 양쪽 `writeContracts` 항목에 `"returnedRows": "SUCCESSFUL_STATEMENT"`를 등록하세요.

[PostgreSQL 변경 행 반환](https://www.postgresql.org/docs/16/dml-returning.html) · [SQL Server OUTPUT](https://learn.microsoft.com/en-us/sql/t-sql/queries/output-clause-transact-sql?view=sql-server-ver16) · [MariaDB INSERT RETURNING](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/inserting-loading-data/insertreturning)

행을 반환하는 DML은 갱신 건수나 자동 생성 키와 구분합니다. JDBC에서는 반환 열의 순번·레이블·getter와 NULL 수신 방식을 확인하세요. INSERT에 사용한 입력 SELECT는 호출부가 받는 결과에 포함되지 않습니다.

[MyBatis 3.5.12 이상](https://mybatis.org/mybatis-3/sqlmap-xml.html)에서는 반환 행을 받는 `<select>`, `@Select`, `@SelectProvider`에 `affectData=true`를 명시하고 반환 매핑과 캐시 무효화 설정을 확인하세요.

`JAVA_DML_EXECUTION_CONTRACT_REQUIRED` 또는 `MAPPER_DML_EXECUTION_CONTRACT_REQUIRED`가 표시되면 실제 실행 메서드, 매퍼 선언 및 생성 키 옵션을 대조한 뒤 다시 분석하세요.

업서트에서 PostgreSQL의 `ON CONFLICT … DO UPDATE`와 MySQL·MariaDB의 `ON DUPLICATE KEY UPDATE`를 대응시킬 때는 충돌 키 및 갱신 대입을 대조합니다.

새 행의 컬럼을 직접 대입하는 `m = EXCLUDED.m`과 `m = VALUES(m)`은 명시한 삽입 컬럼을 기준으로 연결합니다. MySQL 8.0.20부터 `VALUES()` 참조는 사용 중단 예정 문법이므로 대상 버전과 경고 정책을 확인하세요.

동시에 실행되는 쓰기가 직렬화되고 호출자가 변경 건수를 사용하지 않는 경우 양쪽 `writeContracts`에 아래 `upsert` 속성을 추가하세요. `soleUniqueKey`는 실제 스키마에서 즉시 적용되는 유일한 고유 키의 컬럼 목록입니다.

[PostgreSQL INSERT](https://www.postgresql.org/docs/16/sql-insert.html) · [MySQL ON DUPLICATE KEY UPDATE](https://dev.mysql.com/doc/refman/8.0/en/insert-on-duplicate.html) · [MariaDB ON DUPLICATE KEY UPDATE](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/inserting-loading-data/insert-on-duplicate-key-update)

```json
"upsert": {
  "soleUniqueKey": ["id"],
  "concurrency": "SERIAL_WRITES",
  "result": "ROW_COUNT_UNUSED"
}
```

PostgreSQL과 SQL Server 사이에서 `CAST(TRUE AS BOOLEAN)`과 `CAST(1 AS BIT)`를 대입할 때는 스냅샷의 대상 열과 JDBC 타입을 함께 확인합니다. `FLOAT4`와 `REAL`은 `NUM_PREC_RADIX`가 2이고 `COLUMN_SIZE`가 24이며 모든 입력값을 정확히 표현할 수 있어야 합니다.

여러 행을 업서트할 때는 `VALUES`의 각 행에 서로 다른 충돌 키가 있어야 합니다. 매개변수의 값 범위가 겹치는 경우에는 복합 키의 다른 열로 각 행을 구분할 수 있는지 확인합니다. `MERGE`의 소스가 `UNION ALL`로 결합된 상수 행이면 각 행의 키를 같은 방법으로 검사합니다.

복합 키는 구성 열 전체를 비교하며, 한 대상 행에 여러 번 일치하거나 키 중복 여부를 확인할 수 없으면 원문을 유지합니다.

`MERGE`는 같은 고유 키로 대상을 찾고, 갱신 중 그 키를 유지하며, 미일치 시 같은 키를 삽입하는지 확인합니다. 원천 테이블과 파생 조회에서는 일치 조건의 열이 고유 키 전체를 포함하는지 확인합니다. 각 분기의 순서, 조건, 대입 대상과 삭제 효과를 대조합니다.

PostgreSQL과 SQL Server 사이에서 조건부 갱신과 삭제를 함께 사용할 때는 먼저 일치한 분기의 실행 순서를 유지합니다. SQL Server로 옮길 문장은 기존 세미콜론으로 종료되어야 합니다.

[PostgreSQL MERGE](https://www.postgresql.org/docs/16/sql-merge.html) · [SQL Server MERGE](https://learn.microsoft.com/en-us/sql/t-sql/statements/merge-transact-sql?view=sql-server-ver16) · [Oracle MERGE](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/MERGE.html)

</details>

<details>
<summary>시퀀스와 세션</summary>

같은 스크립트에서 양쪽 선언이 검증된 시퀀스는 이후 호출에 사용할 수 있습니다. 다른 파일이나 선언 이전의 호출에는 이 근거를 적용하지 않습니다. `CURRVAL`에 필요한 세션 내 값 할당은 별도로 확인합니다. `dependencyGroup`은 현재값 조회와 선행 발급문, 같은 테이블의 누적 자동 키 할당문을 연결합니다.

서로 다른 파일의 발급 이력은 공유하지 않습니다. 스크립트 전체 검증이 실패하면 같은 그룹에 속하지 않은 조회도 파일 수정은 보류될 수 있습니다.

시퀀스 DDL은 스키마 한정 이름, 명시한 시작값과 최소·최대값, 증감 폭, 순환 및 캐시를 대조합니다. PostgreSQL 16에서 생략한 `START WITH`의 `WITH`와 `INCREMENT BY`의 `BY`는 기존 값과 주석을 유지한 채 대상 구문에 추가합니다.

시퀀스 키를 조회하는 SQL에는 양쪽 시퀀스 정의와 반환 타입을 제공하세요.

[SQL Server의 BIGINT](https://learn.microsoft.com/en-us/sql/t-sql/statements/create-sequence-transact-sql?view=sql-server-ver16) 전체 범위에는 `DECIMAL(19,0)`과 JDBC `BIGINT`를 사용할 수 있습니다.

`DECIMAL(19,1)`은 정수 부분이 한 자리 부족합니다.

MariaDB 10.11에서는 BIGINT의 양 끝값을 시퀀스 범위에 쓸 수 없으며, [Oracle의 증분 절댓값](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CREATE-SEQUENCE.html)은 최댓값과 최솟값 차이보다 작아야 합니다.

단일 행에서 한 번 호출하는 `NEXTVAL`을 확인하며, MyBatis의 `selectKey`와 본문을 함께 검증합니다. 쓰기 계약이 들어 있는 메타데이터 스냅샷에는 `sequenceDdl` 문자열 항목으로 `CREATE SEQUENCE` 문을 추가할 수 있습니다.

[PostgreSQL CREATE SEQUENCE](https://www.postgresql.org/docs/16/sql-createsequence.html) · [Oracle 시퀀스 참조](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Sequence-Pseudocolumns.html) · [MariaDB CREATE SEQUENCE](https://mariadb.com/docs/server/reference/sql-structure/sequences/create-sequence)

같은 세션에서 실행하는 스크립트라면 `migration.transaction-scope: script`의 전제 조건을 확인하세요.

Oracle `CURRVAL`, PostgreSQL `pg_catalog.currval`, MariaDB `PREVIOUS VALUE FOR`는 같은 스크립트에서 같은 시퀀스의 값 발급을 먼저 확인한 경우에만 변환합니다. 원본과 대상의 버전·세션 설정과 시퀀스의 시작값, 증감, 범위, 순환 조건이 앞선 발급과 일치해야 합니다.

현재값 조회에는 독립적인 상수 컬럼을 함께 반환할 수 있습니다. 중간 구문이 실패하거나 세션 상태를 확인할 수 없으면 현재값 조회를 보류합니다.

[PostgreSQL 시퀀스 함수](https://www.postgresql.org/docs/16/functions-sequence.html) · [MariaDB 현재값 조회](https://mariadb.com/docs/server/reference/sql-structure/sequences/sequence-functions/previous-value-for-sequence_name)

</details>

### 공통 SQL 조각의 속성

<details>
<summary>MyBatis include 속성 예제와 제약</summary>

[MyBatis 공통 SQL](https://mybatis.org/mybatis-3/sqlmap-xml.html#sql)의 `include`에서 전달한 속성은 호출별로 해석합니다. 다음 매퍼에서 `read`가 사용하는 값은 `7`입니다.

```xml
<mapper namespace="billing">
  <sql id="amount">CAST(${n} AS INT)</sql>
  <select id="read" resultType="int">
    SELECT <include refid="amount"><property name="n" value="7"/></include> AS amount
  </select>
</mapper>
```

속성 값은 영문자나 밑줄로 시작하는 영문·숫자·밑줄 조합(최대 128자) 또는 숫자열(최대 38자리)로 지정합니다. 중첩 조각은 `value="${outer}"`로 상위 값을 전달할 수 있습니다. `foreach`의 컬렉션과 `trim`의 접두어 등도 호출별로 확인합니다. 치환된 값 자체를 편집해야 하거나 선언이 누락·중복되면 진단을 확인하세요.

</details>

### 매퍼 반복 바인딩

<details>
<summary>조건 분기와 bind 변수</summary>

실행 여부가 확정된 `if`와 `choose`의 선택된 분기에서도 첫 파라미터 앞의 선언을 추적합니다. 이미 저장한 `a`를 `a == null ? null : a`로 복사하면 같은 입력으로 추적합니다. `choose`에서 여러 경로가 가능해도 빠짐없이 같은 별칭과 입력 경로를 선언하면 이후 문장에서 사용할 수 있습니다.

분기마다 다른 속성을 읽으면 같은 값으로 간주하지 않습니다. 중첩 `include`의 속성은 바깥 호출에서 전달한 값으로 해석합니다. 조합 결과가 하나의 정적 이름 또는 정수로 확인된 경우에만 사용합니다.

같은 블록에서 `<bind name="a" value="first"/>`로 저장한 값에 `a == null`과 `a != null`을 반복하면 서로 양립하는 경로만 분석합니다.

이 별칭을 그대로 복사하거나 두 검사 사이에 정적 `include`, `trim`, 결과가 확정된 `if`나 `choose`가 있어도 조건의 관계를 유지합니다. 같은 조건을 가진 공통 SQL 조각을 반복해서 포함할 때도 적용합니다. `a.id`처럼 속성을 다시 읽거나 임의의 OGNL 식이 개입하면 같은 결과를 가정하지 않습니다.

같은 `bind` 값이나 직접 복사한 별칭의 NULL 조건은 `if`·`choose`와 공통 SQL 조각을 통과해도 함께 분석합니다. 예를 들어 첫 `when`이 `a == null`이면 다음 `when`에서는 `a`가 NULL이 아닌 경로만 남습니다. 첫 분기가 `b`를 읽지 않았다면 `b`의 두 가능성은 그대로 유지합니다.

속성 접근이나 메서드 호출의 결과가 매번 같다고 가정하지 않습니다.

`a`와 `b`를 앞에서 `bind`로 저장했다면 `<bind name="key" value="a != null ? a : b"/>`의 `key`는 `a`가 NULL일 때만 `b`를 사용합니다. JSM은 최대 16개 입력의 타입과 값 범위를 선택 순서에 따라 확인합니다.

`foreach` 안에서는 현재 반복의 `item`과 `index`를 먼저 찾고, 모든 호출자가 같은 이름으로 전달한 입력은 반복 변수와 구분합니다.

문장 맨 앞에 `<bind name="items" value="ids"/>`를 선언하고 `<foreach collection="items" item="v" index="i">`로 순회하면 원래 입력인 `ids`에 상한을 설정합니다. 첫 파라미터나 동적 분기 앞에 있는 정적 SQL과 공유 조각에서도 같은 문장의 별칭을 추적합니다.

`MYBATIS_OGNL_BIND_SCOPE_REQUIRED`가 나오면 조건부 선언, 이름 재사용과 계산식에 따라 입력이 달라지는지 확인하세요.

</details>

<details>
<summary>사용자 정의 블록과 반복 횟수</summary>

사용자 정의 파일의 블록 시작·참조·주석 지시문은 파일당 합계 131,072건까지 처리합니다. MyBatis 공급자 리소스와 SQL 기호는 실행당 131,072건의 참조 색인을 공유합니다. 기호명·소유자·파라미터·값 흐름 등 참조 문자열은 발생 위치마다 UTF-16 단위로 합산합니다.

임시 참조와 전체 색인의 각 상한은 33,554,432단위와 JVM 최대 힙 바이트 수의 1/16 중 작은 값입니다. `REFERENCE_INDEX_LIMIT` 또는 `REFERENCE_FLOW_LIMIT`이 표시되면 서로 참조하는 파일을 함께 두고 독립 모듈별로 분석하세요.

한 SQL에서 동적 태그·텍스트·조각 참조·속성 복사를 처리하는 횟수는 누적 65,536회로 제한합니다. `TEMPLATE_EXPANSION_LIMIT`이 표시되면 출력이 없는 빈 조각까지 포함해 같은 조각을 반복해서 참조하는 경로를 확인합니다. 이 한도는 `max-variants`와 별개입니다.

공통 조각에서 오류가 발생하면 호출부와 원인 조각 위치를 함께 확인합니다. 공유하는 SQL 그룹의 변경은 보류하며 독립적인 SQL은 계속 분석합니다.

`foreach`는 호출 코드에서 컬렉션별 최대 크기를 보장할 때 분석합니다. 반복 인덱스만 필요하면 `<foreach collection="ids" index="i">`처럼 `item`을 생략할 수 있습니다. 생략된 이름으로 항목을 참조할 수 없으며 중첩 반복에서는 바깥쪽 항목 이름과 다른 인덱스 이름을 사용하세요.

한 항목의 여러 필드를 바인딩하거나 `if`로 일부 항목을 건너뛰는 경로도 검사합니다. 중첩된 `collection="groups" item="g"`와 `collection="g.ids"`에는 같은 문장 ID로 `groups`와 `groups.ids`의 상한을 각각 등록합니다. 각 그룹의 내부 목록 길이는 독립적으로 계산합니다.

세 단계 이상 중첩해도 바깥쪽 항목의 `g.ids`는 `groups.ids`에 연결합니다. 입력 객체를 직접 참조하는 `_parameter.ids`에는 `ids`의 상한을 등록합니다. 두 상한이 모두 2이면 총 13개 경로가 필요합니다. `item`과 `index`는 바깥 반복의 항목과 인덱스까지 구분합니다.

각 바인딩의 `jdbcType`과 `typeHandler`를 명시하고 중첩된 반복에서는 다른 이름을 사용하세요. 아래 예제는 `example.OrderMapper.findByIds`의 `ids`가 최대 8개라는 입력 계약입니다. JSM은 비어 있는 경로부터 최대 크기까지 SQL과 바인딩 순서를 대조합니다.

Java API에서는 `mapperCollectionBound("example.OrderMapper.findByIds", "ids", 8)`을 사용합니다. `limits.max-variants`는 분석 한도입니다.

[MyBatis foreach](https://mybatis.org/mybatis-3/dynamic-sql.html#foreach)

MyBatis와 iBATIS에서 정적 SQL이 `parameterMap`을 참조하면 각 JDBC `?`를 선언 순서대로 연결합니다. 문자열이나 주석 속 `?`는 제외합니다. 각 입력에 `property`, `javaType`, `jdbcType`, `typeHandler`를 명시하세요.

MyBatis `statementType="CALLABLE"`은 외부 선언의 `mode`를 `IN`·`OUT`·`INOUT`으로 구분합니다. DECIMAL·NUMERIC 출력의 `numericScale`은 프로시저 반환 계약과 함께 확인합니다. 외부 선언과 인라인 마커를 혼합하지 마세요.

다른 파일의 선언은 분석 경로 또는 참조 경로에 포함하세요. 선언이 모호하거나 슬롯 수가 다르거나 동적 태그와 함께 쓰이면 매퍼의 실제 바인딩을 확인하세요.

iBATIS 2의 `iterate`도 같은 설정을 사용합니다. `open`과 `close`를 함께 생략하면 괄호가 추가되지 않습니다. `conjunction`을 생략하면 본문에 적은 구분자만 사용하므로 빈 목록과 여러 항목이 이어지는 경우를 모두 확인하세요.

반복문 안의 `include`는 호출 위치의 컬렉션을 기준으로 해석합니다. 중첩된 공통 조각에서도 `#ids[]#`의 컬렉션 이름과 해당 반복 범위가 일치해야 합니다.

`property="ids"`의 본문에 있는 `#ids[],javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#`처럼 컬렉션의 항목과 JDBC 타입이 확인되어야 합니다.

객체 목록의 속성은 `#ids[].code,javaType=java.lang.Integer,jdbcType=INTEGER,handler=com.ibatis.sqlmap.engine.type.IntegerTypeHandler#`처럼 지정합니다. 반복마다 항목 인덱스와 속성 경로, 바인딩 순서를 대조합니다.

중첩된 `iterate`에서 바깥 속성이 `groups`, 안쪽 속성이 `groups[].ids`이면 본문의 항목은 `groups[].ids[]`입니다. `mapper-collection-bounds`에는 문장 ID 아래에 `groups`와 `groups.ids`의 최대 개수를 각각 지정하세요. 빈 목록도 분석에 포함합니다.

반복 항목을 검사하는 `<isNotNull property="ids[]">` 등의 조건이 일부 항목을 건너뛰어도 바인딩에는 원래 인덱스를 사용합니다. 구분자는 내용이 있는 항목 사이에만 붙습니다. `dynamic`은 각 경로에서 값이 있는 첫 하위 태그의 `prepend`를 처리합니다.

`include`는 실제 참조가 모호하지 않을 때 분석합니다. 개행과 탭을 공백으로 해석한 뒤 한 줄 주석의 실행 경계, 힌트, 실행형 주석 또는 바인딩 본문이 달라지거나 SQL 내부에 런타임 치환이 있으면 생성 SQL을 확인하세요.

[iBATIS 2 개발자 가이드](https://svn.apache.org/repos/asf/ibatis/java/ibatis-2/trunk/ibatis-2-docs/en/iBATIS-SqlMaps-2_en.pdf)

</details>

<details>
<summary>컬렉션 상한 설정과 실행 예제</summary>

```yaml
source:
  path: ./src
  mapper-collection-bounds:
    example.OrderMapper.findByIds:
      ids: 8
migration:
  from: sqlserver
  to: postgresql
```

**설정 파일로 실행**

```shell
java -jar jsm.jar c -C migration.yml
```

**전체 이름으로 실행 · 위와 같은 동작입니다.**

```shell
java -jar jsm.jar convert --config migration.yml
```

</details>

### 세션 상태와 XML 함수

`SESSION_FUNCTION_CONTRACT_REQUIRED`가 나오면 연결 풀에서 같은 연결을 재사용하는지, 설정을 언제 초기화하는지, 키를 발급하는 문장이 조회에 선행하는지 확인하세요.

`XML_FUNCTION_CONTRACT_REQUIRED`는 XML 문서와 조각, 경로 언어, 빈 결과와 여러 노드의 반환 방식, 오류 처리를 대조해야 한다는 뜻입니다. 원본과 대상 함수의 서명만으로 이 동작을 보장할 수 없습니다. 의존 SQL을 함께 검토한 뒤 같은 작업 경로로 다시 분석하세요.

### 난수와 식별자 생성

난수 추출과 시드 변경을 구별합니다. 식별자 생성은 반환 형식에 따라 문자·정수·UUID·바이너리 계약을 구분하며 중첩된 호출도 확인합니다. `RANDOM_STATE_CONTRACT_REQUIRED`가 표시되면 난수의 시드와 세션 상태, 행마다 호출되는 횟수, 정렬이나 표본 선택에 미치는 영향을 확인하세요.

함수명과 반환 타입만 매핑해도 같은 값이나 행 순서가 보장되지는 않습니다. 같은 결과가 필요한 시험에서는 양쪽에 같은 입력값을 바인딩하고 다시 분석하세요. 원본의 무작위 선택이 업무 요건이면 값을 고정하지 말고 대상 환경에서 별도로 검증하세요.

<details>
<summary>DB별 난수 함수 참고 자료</summary>

관련 동작은 [PostgreSQL random과 setseed](https://www.postgresql.org/docs/16/functions-math.html), [MySQL RAND](https://dev.mysql.com/doc/refman/8.0/en/mathematical-functions.html#function_rand), [MariaDB RAND](https://mariadb.com/docs/server/reference/sql-functions/numeric-functions/rand), [SQL Server RAND](https://learn.microsoft.com/en-us/sql/t-sql/functions/rand-transact-sql)와 [NEWID](https://learn.microsoft.com/en-us/sql/t-sql/functions/newid-transact-sql), [Oracle DBMS_RANDOM](https://docs.oracle.com/en/database/oracle/oracle-database/19/arpls/DBMS_RANDOM.html)에서 확인할 수 있습니다.

</details>

### 사용자 정의 함수 매핑

<details>
<summary>함수 계약과 스냅샷 예제</summary>

루틴 본문은 원문을 유지합니다. 커서의 정적 조회와 반환식 안의 괄호로 구분된 조회는 각각 분석합니다. `OPEN ... FOR EXECUTE`에서 문자열을 조합하는 경우에는 일부 리터럴을 완성된 조회로 간주하지 않습니다. `DYNAMIC_EXECUTION`은 동적 실행 지점이 있음을 나타냅니다.

MariaDB 10.11 이상의 [EXECUTE IMMEDIATE](https://mariadb.com/docs/server/reference/sql-statements/prepared-statements/execute-immediate)에서 `CONCAT('SEL', CONCAT('ECT ', '7'))`처럼 비어 있지 않은 ASCII 리터럴만 연결하면 SQL의 분석 근거를 표시합니다.

변수, 미확정 인자 또는 `USING` 절이 남아 있으면 앞부분만으로 판단하지 않습니다. 전체 SQL을 한 리터럴이나 값이 확정된 리터럴 연결식에서 확인하면 내부 조회와 쓰기 중 정적으로 분석한 문장 수를 `DYNAMIC_LITERAL_READ`와 `DYNAMIC_LITERAL_WRITE`로 구분합니다.

실행 결과나 호출 횟수를 뜻하지 않습니다. PostgreSQL의 EXECUTE와 Oracle의 EXECUTE IMMEDIATE는 괄호로 묶인 하위 식을 포함해 모든 피연산자가 확인된 문자열 연결 연산자를, SQL Server의 EXEC는 괄호 안 유니코드 문자열의 덧셈 연산자를 구분합니다.

변수·출력 인자·불명확한 이스케이프가 섞이거나 길이 보존을 확인할 수 없으면 연결 결과를 확정하지 않습니다. `WRITE_SITES`는 정적 쓰기 위치 수, `STATIC_WRITE`는 정적 분석을 통과한 쓰기 문장 수, `WRITE_TARGETS`는 해당 문장이 변경하는 고유 대상 수입니다.

값 흐름에서 `STATIC_READ`는 분석한 정적 조회 수, `MAPPED_FUNCTIONS`는 식별한 함수 계약 수, `TARGET_SIGNATURE_MATCHES`는 모든 호출 위치에서 대상 인자와 반환 계약이 일치한 함수 계약 수입니다. 이 수치는 실행 결과 동등성을 보증하지 않습니다.

`contractId`와 기본 인자의 승인 ID는 JSON 문자열로 작성합니다. 불리언이나 숫자는 이름으로 변환하지 않습니다.

단일 값을 반환하는 함수는 결과 집합 열을 포함할 수 없습니다. 함수 선언을 양쪽에서 유일하게 선택한 뒤 부호 있는 정수끼리 또는 고정소수점끼리 입력의 전체 범위를 수용하는지 확인합니다. 인자 하나의 실제 값만 보고 타입을 좁히지 않습니다.

인자가 초과되면 첫 초과 인자의 위치와 순번을, 생략 승인 근거가 없으면 호출 위치와 첫 누락 순번을 표시합니다. 반환 행의 순번은 0이고 입력 인자의 순번은 1부터 연속이어야 합니다.

`routines` 또는 `routineContracts`에 `"arity": 2`처럼 반환 행을 제외하고 기본 인자를 포함한 전체 인자 수를 지정하면 마지막 인자 행의 누락도 검출합니다. 무인자 함수는 `0`을 사용합니다.

`procedures`에도 같은 수를 지정할 수 있으며 `procedureContracts`의 필수 `arity`와 일치해야 합니다. 원본·대상 함수가 입력 전 범위에서 동일한 결과를 반환하는지 확인한 뒤 각 `metadata.json`의 최상위 `routineContracts`에 해당 함수를 등록합니다.

식별자 네 항목은 각 스냅샷의 `routines` 행에서 가져오고, `contractId`는 원본과 대상에 같은 값을 사용합니다. 아래는 원본 등록 예입니다.

[JDBC 함수 메타데이터](https://docs.oracle.com/javase/8/docs/api/java/sql/DatabaseMetaData.html#getFunctions-java.lang.String-java.lang.String-java.lang.String-)

```json
"routineContracts": [
  {
    "FUNCTION_CAT": null,
    "FUNCTION_SCHEM": "dbo",
    "FUNCTION_NAME": "legacy_amount",
    "SPECIFIC_NAME": "legacy_amount_1",
    "contractId": "amount_v1",
    "evaluation": "PURE_TOTAL_STRICT"
  }
]
```

</details>

<details>
<summary>오버로드와 입력·출력 형식</summary>

`PURE_TOTAL_STRICT`는 같은 입력에 항상 같은 결과가 나오고, 유효한 입력에 예외나 부작용이 없으며, 어느 인자라도 NULL이면 SQL NULL을 반환한다는 확인입니다.

NULL 인자를 받아 함수 본문을 실행하는 경우에는 같은 결정성·예외·부작용 조건을 확인한 뒤 `"evaluation": "PURE_TOTAL_CALLED_ON_NULL"`을 사용합니다. 이때 NULL 입력의 반환값은 함수의 반환 계약을 따릅니다. 양쪽 평가 방식이 다르면 변환하지 않습니다.

스키마로 한정된 스칼라 함수의 인자 순서·타입·NULL과 반환 계약을 대조합니다. 함수 또는 호출 근거가 유일하지 않으면 보고서의 파일·쿼리 ID를 확인하고 계약을 보완한 다음 동일 명령으로 재분석합니다. 함수는 대상 DB에 이미 배치되어 있어야 합니다.

`UDF_ARGUMENT(2)`는 두 번째 인자에서 문제가 확인됐다는 뜻입니다. 중첩 호출은 안쪽 인자부터 바깥쪽 호출 순으로 표시합니다. 스키마와 함수 이름 사이의 주석은 그대로 두며 패키지 이름을 제거할 때 주석의 대상이 모호해지면 원문을 보존합니다.

[Oracle 19c](https://docs.oracle.com/en/database/oracle/oracle-database/19/lnpls/subprogram-parameters.html)와 [PostgreSQL 16](https://www.postgresql.org/docs/16/sql-syntax-calling-funcs.html) 이상의 위치 기반 호출에서 생략 가능한 후행 인자가 있으면 해당 `routineContracts` 항목에 `"trailingDefaultContracts": ["billing.locale", "billing.unit"]`처럼 선언 순서로 등록합니다.

각 ID는 양쪽에서 같은 타입과 값을 갖고 입력 계약을 만족하는 상수임을 확인한 경우에만 사용합니다. 기본적으로 모든 ID는 NULL이 아닌 상수를 뜻합니다. 두 번째 기본값이 SQL NULL이면 같은 항목에 `"trailingDefaultNullability": ["NOT_NULL", "NULL_ONLY"]`를 추가합니다.

모든 기본 인자에 대해 순서대로 지정하세요. 명시적으로 전달한 인자에는 기본값이 적용되지 않습니다. 호출 시 마지막 인자만 생략했다면 마지막 ID를 대조합니다. 변동값·세션 의존값·가변 인자에는 사용하지 마세요. 기본 인자를 갖는 함수에 `fixedArity: true`를 함께 지정할 수 없습니다.

오버로드가 있으면 양쪽 스냅샷의 같은 이름을 가진 모든 후보를 등록합니다. 기본 인자와 가변 인자가 없는 후보에만 `routines`의 `"fixedArity": true`를 지정합니다. 후행 기본 인자가 있는 후보에는 생략 가능한 모든 인자의 계약이 필요합니다.

기본 인자를 생략한 호출이 짧은 오버로드와 일치하면 검토 대상으로 남깁니다. 인자 순서와 타입으로 한 후보만 선택되어야 합니다. 패키지 함수는 `routineContracts.packageName`에 JDBC `FUNCTION_CAT`과 같은 패키지명을 입력합니다.

[Oracle 숫자 포맷](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Format-Models.html)과 [PostgreSQL 숫자 포맷](https://www.postgresql.org/docs/16/functions-formatting.html)에서 `FM000.00`은 양수의 부호 공백을 제거하고 필수 0을 유지합니다.

예를 들어 `7.20`은 `007.20`, `-7.20`은 `-007.20`으로 표시합니다. 음수가 가능한 입력은 부호 자리까지 포함해 결과 폭을 확인합니다.

분기와 집합 연산의 문자열 길이는 문자 수와 UTF-8 바이트 수로 나누어 추적합니다. 예를 들어 한글 한 글자 뒤에 공백 하나가 붙은 `'한 '`은 2문자, 4바이트입니다. 파생 열을 더 좁은 열에 대입할 때는 해당 단위의 최대 길이를 확인합니다. 값이 미확정인 분기를 SQL NULL로 간주하지 않습니다.

</details>

<details>
<summary>문자열 길이와 정렬 조건</summary>

문자열 함수는 양쪽에 JDBC `VARCHAR` 길이(`PRECISION`)와 실제 문자 길이 단위(`migration.from-text-width`, `migration.to-text-width`)를 명시합니다.

NULL 이외의 입력과 반환값이 비어 있지 않고 앞자리 0과 후행 공백을 유지한다고 확인한 경우에만 양쪽 `routineContracts`에 `"characterDomain": "NONEMPTY_PRESERVE_SPACES"`를 지정합니다.

정렬 키로 사용하는 JDBC `VARCHAR` 열에는 `"characterDomain": "PRINTABLE_ASCII_KEY"`를 지정할 수 있습니다. 모든 비NULL 값이 U+0020부터 U+007E까지의 문자로만 구성되고 빈 문자열과 후행 공백이 없을 때만 사용하세요. 내부 공백은 유지됩니다.

양쪽 열에서 각각 같은 값 조건을 확인합니다. SQL에 명시한 정렬 규칙 외에 스냅샷 열의 `COLLATION_NAME`에도 실제 식별자(예: PostgreSQL의 `C`)를 기록할 수 있습니다. 방언과 세션에서 확인한 이진 정렬 규칙에 한해 이 키의 순서 근거로 사용합니다. 이 열에 쓰는 값도 같은 조건을 충족해야 합니다.

조회 컬럼의 근거는 원본·대상 스냅샷의 해당 `columns` 항목에 추가합니다. `tables`와 `columns`의 `TABLE_CAT`, `TABLE_SCHEM`, `TABLE_NAME`을 같은 객체 기준으로 기록합니다. 카탈로그가 다른 열을 섞으면 `SCHEMA_COLUMN_CATALOG_CONFLICT`가 발생합니다.

JDBC `VARCHAR`의 경우 `COLUMN_SIZE`와 UTF-8 길이 단위를 대조하고 실제 비NULL 데이터에 빈 문자열이 없으며 공백 보존을 확인했을 때만 `"characterDomain": "NONEMPTY_PRESERVE_SPACES"`를 지정합니다.

[Oracle INSTR](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/INSTR.html)의 세 번째 인자는 시작 위치이고 네 번째 인자는 발생 순번입니다.

`INSTR('123','2', 2, 1)`은 SQL Server에서 `CHARINDEX('2','123', 2)`로 첫 일치와 시작 위치를 보존합니다.

MySQL과 MariaDB에서 `INSTR(/* data */ '123', /* needle */ '2', 1, 1)`은 인자의 주석과 순서를 지키기 위해 `INSTR(/* data */ '123', /* needle */ '2')`로 변환합니다. 네 번째 인자가 바인딩이거나 반복 검색이 필요하면 해당 인자를 생략하지 않습니다.

`WHERE`에서 확인한 길이 범위는 조건을 통과한 행과 이를 읽는 파생 테이블에 적용됩니다. 문자 수 상한만으로 같은 크기의 UTF-8 바이트 공간에 값이 들어간다고 판단하지 않습니다. 빈 문자열이 들어올 수 있으면 원본과 대상 모두에서 빈 문자열을 NULL과 구별하고 앞뒤 공백을 유지하는지 확인합니다.

확인한 경우 두 스냅샷의 해당 컬럼에 `"characterDomain": "EMPTY_DISTINCT_PRESERVE_SPACES"`를 지정합니다. 이 근거는 직접 조회와 파생 조회, `UNION ALL` 및 DML의 문자열 대입에서 사용합니다. 빈 문자열을 대입할 때는 리터럴과 바인딩에 적용되는 세션 설정도 확인합니다.

NULL이 가능한 바인딩은 별도로 컬럼의 NULL 허용 여부를 대조합니다. 길이 단위가 확인된 `LENGTH`, `CHAR_LENGTH`와 `TRIM(SUBSTR(...))`의 길이 계산은 빈 문자열의 길이 0과 NULL을 구분합니다. 빈 문자열을 NULL로 처리하는 대상에서는 변환을 보류합니다.

구별 여부가 불분명하면 이 항목을 생략합니다.

Java 바인딩에서 `BindContract.varchar("")`는 길이가 0인 값이고 `BindContract.varchar(null)`은 SQL NULL입니다. 여러 호출자의 값을 합쳐도 이 구분을 유지합니다. 빈 문자열이 NULL로 바뀌거나 세션 설정에 따라 의미가 달라질 수 있으면 해당 바인딩 위치에서 검토 사유를 확인하세요.

</details>

<details>
<summary>시간·숫자 범위와 정밀도</summary>

날짜 없는 시각은 `"timeRange": {"min": "08:00:00.123456", "max": "18:00:00"}`처럼 양 끝을 포함한 하루 안의 범위로 지정합니다.

`columns`에서는 해당 TIME 열에, `routineContracts`와 `procedureContracts`에서는 해당 호출의 TIME 인자와 반환값에 공통으로 적용합니다. 양쪽에서 JDBC TIME과 소수 초 자릿수를 확인합니다. PostgreSQL 함수·프로시저는 6자리 기준입니다.

`24:00:00`, 음수 기간, 시간대 표기, 시작보다 이른 종료 시각은 허용하지 않습니다. SQL NULL 허용 여부는 별도로 판정합니다.

시간대 없는 날짜·시간은 `"civilRange": {"min": "2000-01-01", "max": "2099-12-31"}`처럼 실제 확인한 날짜 범위를 지정합니다. `DECIMAL_DIGITS`의 소수 초 자릿수와 JDBC 타입도 일치해야 합니다.

[PostgreSQL timestamp 열](https://www.postgresql.org/docs/16/datatype-datetime.html)은 0~6자리의 정밀도를 구분합니다.

[pgJDBC의 표시 너비](https://github.com/pgjdbc/pgjdbc/blob/REL42.7.5/pgjdbc/src/main/java/org/postgresql/jdbc/TypeInfoCache.java)인 `COLUMN_SIZE`에서 소수 초 자릿수를 추정하지 않습니다.

이 설정은 데이터를 변환하거나 잘라내지 않습니다. `UNION ALL`에서는 각 조회의 대응 컬럼을 대조합니다. `CASE`와 NULL 대체식에서는 모든 분기의 결과 타입을 검사하고 실제로 반환될 수 있는 값의 범위를 합칩니다. 문자열 폭이나 소수 초 정밀도가 줄어들면 검토 대상으로 표시합니다.

타입명에 포함된 길이와 자릿수도 읽습니다. Oracle의 `VARCHAR2(50 BYTE)`와 `VARCHAR2(50 CHAR)`는 길이 단위가 다릅니다. 문자 인코딩은 길이 단위만으로 결정하지 않습니다. 예를 들어 `TIMESTAMP(6)`의 6은 소수 초 자릿수이며 열 표시 폭과 별개입니다.

`DECIMAL(9,2)`의 9와 2는 각각 정밀도와 소수 자릿수입니다. 별도 필드와 충돌하면 `SCHEMA_TYPE_DIMENSION_CONFLICT`가 발생하므로 원본 스키마에서 두 값을 확인하세요.

숫자 인자의 범위를 제한하려면 양쪽 `routineContracts` 항목에 같은 `"numericArguments": {"1": [2, 7], "2": {"min": 1, "max": 9}}`를 넣습니다. 첫 인자는 2와 7만, 둘째 인자는 1 이상 9 이하를 허용합니다. 순번은 1부터 시작합니다.

중첩 호출의 모든 비NULL 후보를 확인합니다. 두 번째 인자가 후행 기본 인자이고 기본값이 7이면 양쪽 계약에 `"numericArgumentDefaults": {"2": 7}`을 추가합니다. 생략된 인자만 기본값과 계약 ID를 비교합니다. SQL에 상수를 삽입하지 않습니다. NULL 처리는 함수의 평가 계약을 따릅니다.

날짜·시간을 받아 숫자를 반환하는 함수에는 `civilRange`로 시간대 없는 입력의 날짜 범위를, `numericResult`로 숫자 반환 범위를 함께 지정할 수 있습니다. `DATETIMEOFFSET`이나 `TIMESTAMPTZ`에는 시간대 없는 입력의 범위를 적용할 수 없습니다.

숫자 반환값의 범위를 확인한 함수에는 양쪽 `routineContracts`에 동일한 `numericResult`를 지정합니다. `"numericResult": [-2, 2]`는 가능한 값이 두 개이며 `"numericResult": {"min": -2, "max": 2}`는 0을 포함하는 구간입니다.

목록은 최대 64개이고 선언 범위와 소수 자릿수를 벗어나면 등록할 수 없습니다. NULL 가능성은 반환 메타데이터로 별도 확인합니다. 값이 확정되지 않은 경우 이 항목을 생략합니다.

시간대 없는 날짜·시간 함수는 양쪽 `routineContracts` 항목에 `"civilRange": {"min": "2020-01-01", "max": "2030-12-31"}`처럼 확인된 양쪽 입력·반환 범위를 함께 등록합니다. 두 날짜를 포함하는 범위이며 JDBC 날짜·시간 타입과 소수 초 정밀도도 대조합니다.

예를 들어 SQL Server `datetime2(6)`과 PostgreSQL `timestamp`의 소수 초 6자리 계약이 일치해야 합니다.

[SQL Server datetime2](https://learn.microsoft.com/en-us/sql/t-sql/data-types/datetime2-transact-sql?view=sql-server-ver16) · [PostgreSQL 날짜·시간 타입](https://www.postgresql.org/docs/16/datatype-datetime.html)

</details>

<details>
<summary>스키마 파일을 지정해 실행하기</summary>

```sh
java -jar jsm.jar c -s ./src -f sqlserver -t postgresql --schema-source .jsm/source-schema/metadata.json --schema-target .jsm/target-schema/metadata.json
```

```powershell
java -jar jsm.jar convert --source ".\src" --from sqlserver --to postgresql --schema-source ".jsm\source-schema\metadata.json" --schema-target ".jsm\target-schema\metadata.json"
```

스냅샷의 제품명·서버 버전은 작업 방언과 대조합니다. 고정소수점 컬럼에는 JDBC 타입, 정밀도, scale, 기수와 NULL 허용 여부가 필요합니다. `SCHEMA_JDBC_PROFILE_MISMATCH`가 나오면 스냅샷의 서버 버전과 명령의 `--from-version` 또는 `--to-version`을 확인하세요.

</details>

### 저장 계획 정적 검증

**별도 설정 없이 만든 계획 검증**

```shell
java -jar jsm.jar v -p .jsm/migration/plan.json
```

**YAML로 만든 계획 검증 · 처음 사용한 설정 파일을 지정하세요.**

```shell
java -jar jsm.jar verify --plan .jsm/migration/plan.json --config migration.yml
```

같은 명령을 Windows PowerShell과 Linux 셸에서 실행합니다. 별도의 YAML 계약으로 계획했다면 해당 설정을 다시 전달합니다. Java API에서는 `VerifyRequest(plan, migration)`을 사용합니다.

입력 파일·참조 파일·스키마·설정·원문·후보 패치의 계약을 대조하고 검증 JSON을 계획 옆에 저장합니다. 기존 계획이나 증거가 일치하지 않으면 해당 파일을 확인하고 동일 입력에서 다시 계획하세요. 기존 불일치 보고서는 보존하며 같은 의미 계획의 파일 적용을 계속 차단합니다.

<details>
<summary>저장한 계획과 현재 입력이 다를 때</summary>

검증과 적용에서 `PLAN_REPLAY_MISMATCH`가 발생하면 JSON과 Java 결과의 `replayDifference`에서 처음 확인된 차이를 확인하세요.

`FORMAT`·`RULES`는 계획 형식과 제품·규칙 버전, `ROOTS`·`FILE_TYPES`는 입력 범위와 유형, `PROFILE`·`CONFIGURATION`은 DB 프로필과 설정, `REFERENCES`·`ENTRIES`·`DIAGNOSTICS`는 참조·파일 해시와 변경 구간·진단에 해당합니다.

`DIRECTION`은 변환 방향이 다른 경우이고 `REVERSE_DIRECTION`은 두 DB가 뒤바뀐 경우입니다. 역방향 변환은 새 계획으로 진행하세요. 원본 복원에는 적용 당시의 저널과 백업을 사용합니다. `NONE`은 재현 차이를 보고하지 않았다는 뜻이며 검증 통과 여부는 `verification`에서 확인합니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 8. 보고서, 판정 및 종료코드

처음에는 실행 폴더의 `report.html`을 열어 [검토 우선순위](#우선순위와-변경-검토)를 확인하세요.

| 확인할 내용 | 열어 볼 파일 |
| --- | --- |
| SQL별 분석 결과와 검토 사유 | `report.html` 또는 `report.xlsx` |
| 자동화에 사용할 분석 결과 | `report.json` |
| 원본에 실제로 반영된 파일과 SQL | 적용을 요청한 실행의 `application-*.json`에서 `fileOutcomes`와 `statementOutcomes` 확인 |
| 복구에 필요한 기록 | 적용 결과의 `journal` 경로와 백업을 함께 보관합니다. [복구 방법](#9-적용-및-복구) |

### 변환 상태 읽기

| 표시 | 뜻 | 다음 행동 |
| --- | --- | --- |
| `APPLIED` | 원본에 반영됨 | `git diff`로 변경 확인 |
| `READY_STATIC` | 정적 검증 통과 | 미리보기였다면 [저장한 계획 적용](#9-적용-및-복구) |
| `UNCHANGED` | 변경 불필요 | 원본 유지 |
| `REVIEW_REQUIRED` | 추가 확인 필요 | 보고서의 사유와 관련 파일 확인 |
| `UNSUPPORTED` | 자동 변환 범위 밖 | 원문을 유지하고 수동 검토 |
| `FAILED` | 처리 실패 | [오류 원인 확인](#10-오류-해결) |
| `RECOVERY_REQUIRED` | 복구 필요 | 추가 적용을 멈추고 [저널 확인](#원본으로-되돌리기) |

### 종료코드

| 종료코드 | 의미 |
| --- | --- |
| 0 | 요청 범위 정상 완료 |
| 2 | 입력 또는 설정 오류. JSON의 `code`와 `action`으로 원인과 조치 방법을 확인하세요. |
| 3 | 검토 필요·지원 불가·불완전 |
| 4 | 검증 불일치 |
| 5 | IO 또는 실행 실패. 탐색 후 사라지거나 읽는 도중 변경된 파일은 `SOURCE_CHANGED`로 집계합니다. 저장·동기화가 끝나면 같은 경로로 다시 분석하세요. |
| 6 | 복구 필요 |

<details>
<summary>경로·참조 오류와 여러 원인의 우선순위</summary>

경로 형식 오류는 `INPUT_PATH_INVALID`, DB와 버전 오류는 `UNKNOWN_DIALECT` 또는 `DB_VERSION_INVALID`로 표시합니다. `INPUT_CHARSET_INVALID`는 문자셋 이름, `FILE_EXTENSION_REQUIRED`는 확장자 목록을 확인하세요.

`APPLY_MODE_CONFLICT`가 나오면 `--apply` 또는 `--dry-run` 중 하나만 사용하세요. `ENCODING_NUL_CHARACTER`는 디코딩 후에도 본문에 NUL 문자가 남은 경우입니다. 바이너리 파일 여부와 UTF-16 바이트 순서를 확인하세요.

`REFERENCE_INPUT_INTERNAL_FAILURE`와 `REFERENCE_RESOLUTION_INTERNAL_FAILURE`는 각각 매퍼 입력 연결과 참조 관계 확인 과정에서 발생한 내부 오류입니다. `JAVA_SQL_INTERNAL_FAILURE`는 Java에 포함된 SQL 분석 중 발생한 내부 오류입니다.

독립 SQL의 분석 결과는 확인할 수 있지만 종료코드 5이면 부분 적용도 차단됩니다. 원본을 유지하고 진단 코드와 오류 그룹으로 원인을 확인한 뒤 수정된 엔진에서 같은 경로를 다시 분석하세요.

복수 원인 우선순위: 6 > 5 > 4 > 3 > 2 > 0. CI에서는 종료코드를 확인합니다. `-F json`은 표준 출력에 JSON만 씁니다. 파일 분석의 진행 상황과 최종 처리 건수, 보고서 오류 수, 소요 시간, 종료 코드 및 생성한 보고서 폴더는 표준 오류에서 확인합니다.

`-q`는 일반 진행 표시와 요약을 숨기며 오류 진단은 유지합니다. 비대화형 실행에서 입력을 기다리지 않습니다.

</details>

### 우선순위와 변경 검토

<details>
<summary>검토 순서와 SQL별 판정</summary>

`result.getAssessments()`와 JSON의 `assessments`에서 `executionPlanChecks`는 해당 SQL을 외부 DB 환경에서 비교할 때 확인할 항목입니다. `COLUMN_EXPRESSION_ACCESS`는 원본의 비교·범위·목록·NULL 조건에서 컬럼에 CAST나 함수 등을 적용한 경우입니다.

조인 키도 포함합니다. 상수나 바인드에만 적용한 연산은 제외합니다. 인덱스 사용 여부는 양쪽 실행계획에서 확인하세요.

`PREDICATE_ACCESS`는 조건절과 인덱스 접근, `JOIN_STRATEGY`는 조인 순서와 방식, `SORT_AND_PAGE`는 정렬과 페이징, `GROUP_AND_WINDOW`는 집계와 윈도, `MATERIALIZATION`은 중간 결과 생성을 뜻합니다.

`MEMBERSHIP_PAGE_WRAPPER`는 `IN`·`NOT IN`의 행 제한을 유지하기 위해 MySQL·MariaDB에서 파생 테이블이 필요한 경우입니다. 이미 해당 형태인 SQL은 이 항목을 새로 표시하지 않습니다.

`PARTITION_ACCESS`, `SAMPLING`, `HINT_SCOPE`, `REMOTE_ACCESS`, `WRITE_AND_LOCK`은 각각 파티션 접근, 샘플링, 힌트 범위, 원격 접근, 쓰기와 잠금입니다. 빈 목록도 실행계획의 일치를 보증하지 않습니다. 정적 확인 항목은 검증·적용 판정을 바꾸지 않습니다.

JSON의 `assessments` 및 XLSX·HTML의 **이전 우선순위**에서 차단, 정보 필요, 수동 검토, 자동 변환, 유지, 참조 순으로 확인합니다. 의존 그룹은 함께 확인할 항목을 묶습니다.

원본 후보(`sourceCandidates`)는 원본에서 확인한 인용 구분자·주석·연산자와 `APPLY`, `ON CONFLICT` 같은 구문에 공통으로 맞는 방언입니다. 단서가 없거나 서로 충돌하면 빈 목록으로 표시합니다.

같은 오류라도 파일과 문장에 적용된 프로필에 따라 필요한 원본 버전과 대상의 직접 지원 조건을 따로 안내합니다. 후보는 자동 적용하지 않습니다. `guidance`에서 버전·스키마·세션 근거 및 구문 대안을 확인하세요. 대상 구문 조건에 표시되는 최소 버전과 기준 버전은 직접 지원을 검토할 때 쓰는 정보입니다.

버전이 불명확하면 배포 서버의 세부 버전을 확인하세요. `databaseIdProvider`의 별칭을 바꾸는 경우 연결된 매퍼 전체가 같은 의존 그룹에 속합니다. 실제 적용 가능 여부는 계획 검증과 적용 결과에서 확인하세요. XLSX는 시트별 첫 행에서 필터와 정렬을 사용할 수 있습니다.

</details>

### 보고서 비교

이전 결과를 비교할 때는 같은 루트, DB 프로필, 규칙 버전과 설정을 사용하세요. `runId`는 실행별 식별자이며 `ruleVersion`은 제품 버전과 규칙 계약의 해시를 포함합니다. `limits`에서 실행에 사용한 제한값을 확인할 수 있습니다.

**이전 보고서와 현재 보고서 비교**

```shell
java -jar jsm.jar cmp -b before/report.json -c after/report.json
```

**더 오래된 보고서까지 포함해 비교**

```shell
java -jar jsm.jar compare --baseline before/report.json --current after/report.json --history earlier/report.json
```

<details>
<summary>과거 보고서와 조치 항목 비교</summary>

`--history`는 기준 보고서보다 앞선 결과입니다. Java에서는 `new CompareRequest(baseline, current, history)`로 전달합니다. 호출자와 참조 대상의 모듈, DB 설정, Java·매퍼 실행 경로 수와 바인딩을 대조합니다.

기준 시점에 해결된 원인이 동일 호출 문맥에서 다시 나타나면 `RECURRED`, 이력 근거가 없으면 `NEW_FINDING`으로 표시합니다. 같은 파일·쿼리 ID에서 분석 근거와 규칙이 같고 변경 범위도 같은 폭으로 이동하면 `MOVED`, 규칙이나 범위가 달라지면 `CHANGED`로 표시합니다.

호출 횟수, 참조 해석 상태 또는 전달 타입 등 호출 문맥이 달라지면 `UNCONFIRMED`로 표시합니다. 파일 경로가 달라지면 추가와 삭제로 구분합니다.

`remediations`와 Java의 `result.getRemediations()`는 원인·DB 프로필·조치별로 묶은 진단을 우선순위 순으로 제공합니다. `risk`와 `priority`는 직접 진단과 연결된 SQL 중 가장 시급한 조치를 기준으로 합니다.

`category`와 `diagnosticIndices`는 직접 원인을 나타냅니다. `diagnosticIndices`는 `diagnostics`의 0부터 시작하는 위치입니다.

`result.getAffectedAssessments(group)`에 같은 실행의 검토 그룹을 전달하면 직접 진단된 SQL과 관련 선언·호출자를 우선순위 순으로 한 번씩 조회할 수 있습니다. 함수 문제는 소유자·인용 규칙과 인자 순서·타입·정밀도를 반영한 비식별 키로 구분합니다.

같은 순서의 `editorLocations` 또는 Java의 `Diagnostic.editorLocation()`에서 파일과 확인된 행·열을 열고, `dependencyGroups`와 `assessments`의 `dependencyGroup`을 대조해 연관 SQL을 확인하세요.

설정이나 매핑을 수정하면 같은 입력과 참조 경로를 유지하고 `--apply`를 빼고 `convert --dry-run`으로 재분석하세요.

PostgreSQL에서는 `RETURNING`과 다중 행 `VALUES`를 8.2부터, `WITH`를 8.4부터, `ON CONFLICT`를 9.5부터 구분합니다. MariaDB는 일반 `WITH`에 10.2.1, `WITH RECURSIVE`에 10.2.2 이상이 필요합니다.

Oracle 23ai의 다중 행 `VALUES`는 해당 구문을 유지할 수 있습니다. 이전 Oracle 버전과 PostgreSQL 8.2 미만에서는 행별 타입 및 쓰기 계약을 확인한 경우 한 문장의 `UNION ALL`로 변환합니다.

SQL Server의 직접 `INSERT ... VALUES`는 1,000행 한도도 별도로 확인합니다.

</details>

<details>
<summary>버전 제약과 SQL별 검토 사유</summary>

변경이 없거나 검토가 필요한 SQL도 버전 규칙이 있는 구문은 `nativeChecks`와 HTML·XLSX의 **구문 버전 조건**에서 양쪽 방언의 직접 지원 여부를 확인할 수 있습니다. `relatedRuleIds`로 구문 버전 조건을 공유하는 카탈로그 규칙을 찾을 수 있습니다.

`grammarTestIds`는 구문에 직접 연결된 시험 목록입니다. 이 목록만으로 규칙 적용 여부나 시험 통과 여부를 판단할 수 없습니다. `sourceContext`, `targetContext`, `feature`로 구문별 평가와 연결합니다.

`FORBIDDEN`은 해당 원문 구문을 그대로 사용할 수 없다는 뜻이며 대체 구문의 검증 결과는 별도로 확인합니다. `UNKNOWN`이면 정확한 버전과 설정을 확인하세요.

양쪽 DB와 버전을 지정한 `dialects` JSON의 `rules[].profileChecks`는 각 구문별로 원본과 대상 버전 조건을 나란히 보여 줍니다. `ALLOWED`는 해당 구문의 버전 조건을 충족한다는 뜻입니다. 반환 계약이나 실행 결과의 동등성은 별도로 확인하세요.

```shell
java -jar jsm.jar ls -f postgresql -t sqlserver --from-version 16 --to-version 2022 -F json
```

`sqlShapes`는 리터럴과 식별자 원문을 제외한 SQL 구조 분류 키입니다. 동적 SQL은 여러 키를 가질 수 있습니다. 스크립트 전체 결과에는 각 문장에서 확인한 기능과 구조 키를 중복 없이 표시합니다. 일부 문장이 실패해도 나머지 문장의 정보는 유지되며, 각 문장의 바인딩과 반환값은 개별적으로 검증합니다.

`SQL_SHAPE` 집계는 반복 검토 대상을 찾는 용도로만 사용하세요. 키가 같아도 바인딩과 반환 계약은 각각 확인합니다.

SQL별 `reasons`는 해당 SQL과 소속 파일의 직접 원인입니다. `assessment.dependencyBlocked`는 해당 SQL 또는 연결된 의존 범위가 보류되었는지를 표시합니다. CSV·HTML·XLSX의 변환 계획에서 `의존 그룹`과 `의존 차단` 열로 같은 판정을 확인합니다.

이 값이 참이면 부분 적용을 허용해도 미리보기와 실제 쓰기에서 해당 변경을 제외합니다. 거짓이어도 파일 해시·권한·잠금 등 적용 검사는 별도로 수행합니다.

공통 조각이나 트랜잭션으로 연결된 항목의 원인은 `dependencyGroup`을 키로 JSON의 `dependencyReasons` 또는 Java의 `result.getDependencyReasons()`에서 조회합니다.

JSON 보고서의 `independentReady`, Java의 `result.getIndependentReadySql()`과 세부 집계의 `Total.independentReady`는 참조 전용 SQL과 공유 정의를 제외하고 `READY_STATIC` 중 의존 차단이 없는 SQL만 셉니다.

CLI에서는 변환 계획 건수를 분모로 함께 표시합니다. 미해결 오류가 있으면 기본 적용은 여전히 전체 차단됩니다. 그룹의 가장 시급한 원인이 검토 우선순위에 반영됩니다. 개별 처리 상태와 직접 원인별 건수는 그대로 유지됩니다.

`MigrationResult.getFileModules()`와 계획의 `fileModules`는 명시한 모듈에 속한 파일 키와 모듈 ID를 연결합니다. `source.profiles[].root` 또는 `SourceProfile.inRoot(...)`로 지정한 경계가 중첩되면 가장 가까운 경로를 사용합니다.

ID는 정규화된 절대 경로에서 생성되므로 폴더를 옮기면 새 계획을 생성하세요. 명시한 경계가 없으면 `Assessment.module`은 해당 루트 ID입니다. 구문별 DB 선택과 모듈 소속은 독립적입니다. Java API에서는 `MigrationResult.Dimension.MODULE`로 합계를 구합니다.

`assessmentTotals`는 루트·모듈·파일·방향·난이도·상태·의존 그룹·SQL 구조·기능·규칙·사유별 합계입니다. `summarize`는 선택 목록을 한 번 순회해 요청한 차원 순서로 집계하며 중복 차원은 한 번만 표시합니다.

목록이나 원소, 차원에 `null`을 전달하면 `IllegalArgumentException`이 발생합니다. 공유 정의, 참조 SQL, 수량 미확정 항목은 대상 SQL 수에서 분리합니다. 한 SQL에 여러 기능이나 규칙이 해당할 수 있으므로 서로 다른 기능의 합을 전체 SQL 수로 사용하지 마세요.

Java에서는 `result.getAssessments()`, `result.getAssessmentTotals()` 또는 `result.selectAssessments(filter, order)`와 `MigrationResult.summarize(selection, MigrationResult.Dimension.FILE)`을 사용합니다.

</details>

### 변경 내용과 검증 근거

<details>
<summary>변경 전후 SQL과 원문 좌표</summary>

두 명령은 같은 변경 내용을 서로 다른 새 폴더에 저장하는 예입니다. 하나만 선택하세요.

**단축형으로 변경 내용 저장**

```shell
java -jar jsm.jar c -s src -f oracle -t postgresql -D -o review-short
```

**전체 이름으로 변경 내용 저장**

```shell
java -jar jsm.jar convert --source src --from oracle --to postgresql --preview-diff --output review-full
```

계획·보고서·스키마 스냅샷과 SQL 리터럴의 JSON 트리는 문서당 값과 컨테이너를 합쳐 최대 1,048,576개까지 읽습니다. 최대 힙이 512MiB 미만이면 최대 힙 바이트 수를 512로 나눈 값이 상한입니다. 계획·검증 증거·복구 저널을 저장할 때도 같은 개수 제한이 적용됩니다.

문서 크기는 16 MiB와 입력 버퍼 한도 중 작은 값까지 허용합니다.

`JSON_DOCUMENT_VALUE_LIMIT`, `VERIFICATION_EVIDENCE_LIMIT`, `REPLAY_DOCUMENT_LIMIT` 또는 `JOURNAL_SIZE_LIMIT`이 표시되면 공통 참조를 보존한 채 독립된 작업 범위로 나눠 동일한 설정으로 다시 생성하세요.

Java API에서 쓰기가 실패하면 해당 스트림에 기록된 문서 전체를 폐기하세요.

변경 계획의 `ranges`는 원본의 UTF-16 문자 위치 `start`·`end`와 BOM을 포함한 파일 바이트 위치 `byteStart`·`byteEnd`를 0부터 기록합니다. 끝 위치는 범위에서 제외합니다.

`startLine`·`startColumn`과 `endLine`·`endColumn`은 1부터 시작하고 열은 유니코드 코드 포인트로 셉니다. 미리보기와 적용을 위해 보관하는 변경 내용이 한도를 넘으면 `PATCH_PAYLOAD_LIMIT`으로 쓰기를 차단합니다. 공통 참조를 유지하면서 독립된 작업 경로로 나누어 다시 실행하세요.

`-D`는 변경 전후 줄의 원문을 로컬 `preview.patch`에 출력하는 데 동의하는 옵션입니다. 파일 입력 전용이며 별도 질문 없이 실행합니다. 민감한 값을 포함할 수 있으므로 외부로 전송하지 마세요. UTF-8 검토용 패치는 CR, LF, CRLF를 각각 줄 경계로 인식하고 단독 CR은 검토용 파일에서 LF로 표시합니다.

정적 검증된 후보만 표시하며 원본 인코딩과 BOM은 실제 적용 시 보존합니다. 미리보기 전후에 입력과 스키마를 다시 대조합니다. Java API의 `writePreview`가 실패하면 임시 출력 전체를 폐기하고 재분석하세요. 적용 후 각 저장소에서 `git status --short`와 `git diff --`를 확인합니다.

복구가 필요한 경우 적용 결과의 `recoveryArguments`에 표시된 인자를 사용하고 기존 설정이 있다면 동일한 `-C`를 추가하세요.

</details>

<details>
<summary>계획 비율과 정적 검증 비율</summary>

JSON 보고서와 저장 계획의 `sqlCoverage`, Java API의 `MigrationResult.sqlCoverage`는 SQL 단위로 집계합니다. `verify`와 `apply`는 저장된 집계가 있으면 재분석한 SQL 항목과 대조하며 불일치 시 `ENTRIES`로 표시합니다.

처음 달라진 구문·참조·진단이 현재 분석에 있고 원본 좌표가 확인되면 `verify`의 `unverifiedLocations`와 `apply`의 `replayLocation`에서 `PLAN_ENTRY_MISMATCH` 위치를 확인할 수 있습니다.

위치는 현재 파일에서 가져오며 집계만 다르거나 저장 계획에만 남은 항목에는 임의 위치를 표시하지 않습니다. 파일 오류와 SQL 단위 오류를 구분하며, 공통 조각과 참조 전용 SQL은 작업 대상 분모에서 제외합니다.

매퍼에서 펼친 SQL 경로는 `mapperPaths`, Java 조건식에서 펼친 SQL 경로는 `javaPaths`에 집계합니다. `extraPaths`는 각 SQL의 첫 경로를 제외한 추가 경로 수입니다.

Java API의 계획 항목 `Entry.extraPaths()`와 문장 평가 `Assessment.extraPaths`, CSV·XLSX 변환 계획의 `추가 분기` 열에서 같은 수치를 확인할 수 있습니다. 본문 1경로와 `selectKey` 2경로를 함께 확인하면 SQL 2건, 매퍼 경로 3개, 추가 경로 1개입니다.

Java 제공자의 두 분기가 각각 매퍼 경로 2개로 전개되면 최종 경로는 4개, 추가 경로는 3개입니다. 일반 SQL 1개와 매퍼 경로 2개로 갈라지면 `max-variants` 한도에 3개를 반영합니다. 키 선택 자체가 불분명하면 총 SQL 수와 비율을 미확정으로 표시합니다.

Java 문자열 연결에 조건식이 포함되면 각 분기에서 바인딩과 반환 계약을 확인하고 공유 문자열의 변경이 일치하는 경우에만 계획을 만듭니다. 분기 수는 실제 호출 횟수와 다릅니다.

HTML·XLSX의 평가 집계와 Java API의 `MigrationResult.Total`에서 각 그룹의 변환 계획·변경 불필요·검토·실패 SQL 수와 매퍼·Java 경로 수를 대조할 수 있습니다. 한 SQL이 여러 기능이나 규칙에 속하면 해당 그룹마다 집계되므로 그룹 합계를 전체 SQL 수로 사용하지 마세요.

| 항목 | 계산 기준 |
|---|---|
| `identified` | 확인된 대상 SQL 수. 함께 검증하는 본문과 selectKey는 같은 판정을 공유합니다. |
| `conversionPercent` | 정적 변경 계획에 포함된 SQL 수(`ready`) ÷ 대상 SQL 수 × 100 |
| `staticVerificationPercent` | 변경 계획 및 변경 불필요 SQL 수(`ready + unchanged`) ÷ 대상 SQL 수 × 100 |
| `review`, `failed`, `references` | 검토 필요, 실패, 참조 전용 SQL 수(이미 대상 방언으로 지정된 SQL 포함) |
| `excludedFiles`, `unresolvedUnits` | 제외된 바이너리 파일 수와 SQL 건수를 확정할 수 없는 항목 수 |

전체 건수가 미확정(`complete=false`)이거나 대상 SQL이 없으면 두 비율은 `-1`이며 화면에서 생략됩니다. 정적 검증 비율은 실제 적용률이나 DB 실행 결과의 일치율을 뜻하지 않습니다.

</details>

<details>
<summary>적용 전 검사와 파일별 결과</summary>

HTML과 XLSX의 `처리 요약`에서 전체 처리 수, 대상 SQL, 참조와 동적 경로, 파일 대조 결과를 구분합니다. 수량이 미확정이거나 대상 SQL이 0건이면 비율을 표시하지 않습니다. HTML의 각 표는 1,000행 단위로 접어 볼 수 있습니다. XLSX는 제목 행을 포함해 시트당 최대 1,048,576행을 기록합니다.

개별 보고서를 쓸 수 없으면 나머지 파일 생성을 계속합니다. JSON 요약의 `reportFailures`에서 실패 파일을 확인하세요. 출력 폴더를 만들지 못하면 `failedOutput`과 표준 오류에 요청한 절대 경로가 표시됩니다. 기존 폴더는 그대로 두고 `-o`로 새 폴더를 지정하세요.

`WRITE_SPACE_INSUFFICIENT`가 보이면 장치의 여유 공간과 계정 할당량을 확인하고, `WRITE_STORE_READ_ONLY`이면 쓰기 가능한 로컬 장치를 선택하세요. `doctor`의 쓰기 가능 판정은 검사 시점의 상태이며 전체 보고서 용량을 예약하지 않습니다.

`failureStage`는 `REPORT_GENERATION`, `exitCode`는 5이며 `application`은 소스 적용 상태를 별도로 나타냅니다.

`PATCH_UNOWNED_CONTENT`는 원본 또는 허용 범위 밖 내용이 다를 때, `PATCH_CANDIDATE_MISMATCH`는 후보와 계획의 내용이 다를 때 표시됩니다. 원본 해시·위치·적용 규칙을 대조하고 같은 경로와 설정으로 새 계획을 생성하세요.

대상 구문 분석이 실패해도 편집 범위와 원본 문자열을 대조한 뒤에만 대상 오류의 위치를 원본으로 환산합니다.

적용과 내보내기 직전에 편집 범위·규칙·의미 계약과 변경 전후 해시를 다시 대조합니다. `PATCH_EVIDENCE_MISMATCH` 또는 `PATCH_COORDINATE_MISMATCH`가 표시되면 원본과 설정을 확인하고 새 계획을 생성하세요.

`PATCH_BYTE_MISMATCH`는 생성한 파일의 바이트가 승인된 변경과 일치하지 않아 저장을 중단했다는 뜻입니다. 같은 입력에서 반복되면 오류 코드와 비식별 재현 조건을 관리자에게 전달하세요.

HTML·Excel의 변환 계획에서 `원문 좌표와 검증 계약` 열을 확인하세요. 문자 위치는 UTF-16 코드 단위이고 바이트 위치는 원본 파일 기준입니다. 둘 다 0부터 시작하고 끝 위치는 포함하지 않습니다. 긴 목록은 요약되며 전체 범위는 계획 JSON에 있습니다.

JSON의 `entries[].ranges[]`와 Java API의 `MigrationResult.Change`에서 SQL 변경별 `rule`, `sourceContract`, `targetContract`를 확인합니다. 양쪽 계약은 방언과 지정 버전을 표시하며 타입이 연결된 위치에는 입력 또는 반환 타입 근거를 덧붙입니다.

JSON 존재 조건은 `JSON_MEMBER_EXISTS`에 양쪽 연산자·함수 종류, 문서 전달 방식, 일치 조건, 경로 수와 바인딩된 경로 수를 표시합니다. 문서 본문과 키 값은 포함하지 않습니다. 와일드카드가 16열을 넘으면 같은 타입과 NULL 조건이 연속되는 구간을 앞에서부터 최대 16개 표시합니다.

`DOMAINS_SHA256`은 생략된 구간까지 포함한 전체 열 순번·타입·NULL 조건의 해시입니다. 열 이름이나 실제 데이터는 포함하지 않습니다. `unspecified`는 버전 정보가 없음을 뜻합니다. XML 선언처럼 SQL 밖의 변경에는 SQL 계약이 없습니다. 정적 분석 근거와 실제 DB 실행 결과는 별도로 확인합니다.

작업 디렉터리에는 plan.json과 선택 HTML/XLSX/JSON 보고서, 명시적으로 요청한 patch, 적용 시 journal 및 보호된 backup이 저장됩니다.

CLI는 계획 폴더에 작업마다 새 UUID로 `verification-*.json`, `application-*.json`, `recovery-*.json`을 저장합니다. `STATUS_OUTPUT_FAILED`이면 콘솔의 결과와 저널 경로를 보관하세요. 상태 파일 기록 오류의 종료 코드는 5이며 복구가 필요하면 6이 우선합니다.

이미 적용된 변경은 상태 파일 저장 실패만으로 취소되지 않습니다. 각 보고서는 파일:행:열, query/mapper ID, 규칙 ID, 위험도, 근거, 추천 조치와 상태를 제공합니다. 보고서에서 반복 문제를 그룹화해도 각 원본 위치는 유지합니다. `compare` 명령은 신규·해결·재발·삭제·이동을 구분합니다.

</details>

<details>
<summary>정적 검증 범위와 재현 실패 원인</summary>

`scope`는 `STATIC`입니다. `staticVerified`는 정적 재검증 합격이며 `compared`는 다시 확인한 정적 SQL 항목 수입니다. 참조 전용 입력, 공통 조각, 구분자와 클라이언트 명령은 `compared`에서 제외합니다.

`unverifiedScopes`는 실행(`RUN`), 파일(`FILE`), 스크립트 명령 등 비SQL 단위(`SCRIPT`), 개별 SQL(`SQL`)별 사유와 건수를 제공합니다.

`staticInputs`는 요청의 기본 방언·버전, 로컬 스키마 지정 여부, 세션 설정 키 수, 원본 프로필 재정의 수, 매퍼 컬렉션 한도 선언 수와 트랜잭션 범위를 표시합니다.

`sourceSessionConstraints`와 `targetSessionConstraints`에는 기본 프로필에 선언한 설정 이름만 정렬해 표시합니다.

`source`와 `target` 각각의 `TextWidth`와 `Backslash`는 해석 기준을, `WeekStart`, `StatementClock`, `RecursionLimit`은 전제의 선언·확인 상태를 나타냅니다.

기본 원본과 대상의 `sourceSchemaKind` 및 `targetSchemaKind`는 로컬 DDL(`LOCAL_DDL`), 조건부 의존성이 남은 DDL(`PARTIAL_DDL`), JSON 스냅샷(`LOCAL_SNAPSHOT`), 미지정(`ABSENT`), 입력 오류가 보고된 경우(`INVALID`)를 구분합니다.

대상이 `ABSENT`이면 원본에서 추론한 결과를 대상 메타데이터와 대조한 것으로 해석할 수 없습니다. `sourceProfile.1.`부터 선언 순서대로 `scope`(파일·네임스페이스·쿼리), `root`(전체 또는 선택한 루트), `dialect`(방언과 버전), `schema`와 세션 전제도 확인할 수 있습니다.

`INHERITED`는 기본 원본과 방언·버전·세션 조건이 일치해 원본 스키마를 함께 쓰는 경우입니다. 경로 패턴과 매퍼 ID, 세션 값은 이 요약에 포함하지 않습니다. 입력 지정 자체는 근거 검증을 뜻하지 않습니다. `databaseExecution`은 `NOT_PERFORMED`입니다.

`unverifiedLocations`에는 원문을 제외한 진단 위치와 조치가 최대 1,024건 제공되며 추가 건수는 `omittedLocations`에서 확인합니다.

저장 계획을 재현하지 못하면 `compared`는 0이며, `unverifiedScopes`에서 실행 사유와 함께 파일·스크립트·SQL별 진단을 확인할 수 있습니다. 재현하지 못한 계획에는 새 검증 증거를 연결하지 않습니다. 같은 원본 파일이 두 실행에서 모두 누락돼도 `PLAN_INPUT_UNAVAILABLE`로 보고합니다.

작업 경로와 읽기 권한을 확인한 후 계획을 다시 생성하세요. `PLAN_FORMAT_INVALID`는 계획 파일의 인코딩이나 JSON 형식이 잘못되었음을 뜻합니다. `verify`와 `apply`는 계획을 읽을 수 없으면 JSON에 이 코드를 기록하고 종료 코드 2를 반환합니다.

중복 키가 없는 원본 계획을 사용하거나 같은 설정으로 계획을 다시 생성하세요. 형식 오류가 있으면 부분 적용을 허용해도 파일을 변경하지 않습니다.

</details>

| 검증 상태 | 의미와 조치 |
|---|---|
| `PASSED` | 정적 대조를 통과했습니다. 실제 DB 결과는 별도로 확인합니다. |
| `MISMATCH` | 계획·입력·검증 증거가 일치하지 않습니다. 원본과 설정, 계획의 출처를 확인합니다. |
| `PARTIAL` | 검토 항목, 취소, 한도 도달 또는 만료된 스냅샷 등으로 검증이 불완전합니다. 해당 사유를 해결한 뒤 다시 검증합니다. |
| `ERROR` | 분석 실패나 입력 접근 오류가 발생했습니다. 진단과 읽기 권한을 확인합니다. |

<details>
<summary>적용 상태와 검증 JSON 해시</summary>

적용은 `NOT_APPLIED`, `APPLIED`, `SKIPPED`, `ROLLED_BACK`, `RECOVERY_REQUIRED`로 보고합니다.

검증 JSON의 `planHash`는 계획 바이트의 해시입니다. `evidence.planId`는 분석 범위·설정·입력 및 후보 패치를 식별합니다. 계획 JSON의 들여쓰기를 바꿔도 동일한 의미 계획의 불일치 기록이 적용을 차단합니다.

저장된 정적 합격 기록에 증거가 없거나 누락 항목이 있거나 비교 건수가 현재 계획의 변환 가능 SQL과 변경 불필요 SQL의 합계와 다르면 적용을 차단합니다.

</details>

### JAA 호출 영향도

<details>
<summary>Java API로 호출 영향도 연결하기</summary>

Java API에서 선택적으로 `MigrationResult.assessJaa(report, anchors)`를 호출합니다. `report`에는 JAA r9 `analysis-result.json`의 UTF-8 원문을 전달합니다. `JaaImpact.Anchor`는 JAA 분석 당시 확보한 다음 값을 순서대로 받습니다.

| 인자 | 의미 |
|---|---|
| `sqlId`, `module` | JAA SQL 선언의 안정 ID와 모듈 |
| `path`, `queryId` | JSM 루트 기준 파일 키와 쿼리 식별자 |
| `sourceOffset` | JSM `Entry.sourceOffset`과 대조할 UTF-16 위치(0부터 시작) |
| `sha256`, `reportSha256` | 원본 파일 바이트 및 JAA 보고서 UTF-8 원문의 SHA-256 소문자 16진수 |

JAA가 `PARTIAL`로 기록한 보고서에서도 식별 정보가 일치하는 연결을 확인할 수 있습니다. 이때 개별 연결은 최대 `PARTIAL_EVIDENCE`로 표시됩니다. `COMPLETE`와 `PARTIAL` 이외의 상태는 `INCOMPLETE_REPORT`로 표시하며 연결을 제공하지 않습니다.

JAA 보고서의 해시는 SQL 파일의 해시를 대신할 수 없습니다. 과거의 원본 식별 정보를 현재 파일로 재생성하면 이전 분석과의 차이를 확인할 수 없습니다. 입력 상한은 보고서 16,777,216 UTF-16 단위와 연결 정보 100,000건입니다.

반환값의 `links`는 SQL별 API·호출 ID, 해당 API의 호출 대상과 DTO 필드 후보, 테이블·컬럼 이름의 해시를 제공합니다. 서비스 및 필드 후보는 API 단위의 관련 정보입니다. SQL 호출 ID가 유효한 API에서만 후보를 가져옵니다.

API ID가 중복되면 관련 SQL을 `AMBIGUOUS`로 표시하고 해당 연결의 후보를 제외합니다. 일부 필드나 호출 정보가 손상되면 확인된 근거를 유지하고 `PARTIAL_EVIDENCE`로 표시합니다. `MATCHED`는 제공한 근거의 대응을 뜻하며 실제 호출이나 DB 실행을 보증하지 않습니다.

누락·중복·버전 충돌과 원문 불일치는 `status` 및 `unmatchedAnchors`에서 확인합니다. `unanchoredSqlUnits`는 연결 키가 배정되지 않은 변환 대상 SQL 수입니다. 보고서 자체가 유효하지 않으면 이 수치를 제공하지 않습니다. JAA 정보로 미확정 SQL을 자동 승인하지 않습니다.

같은 분석 결과 `result`에서 생성한 `impact`를 JSON, HTML, XLSX에 포함할 수 있습니다.

```java
JaaImpact impact = result.assessJaa(report, anchors);
result.writeReport(System.out, impact);
io.utililabs.jsm.report.ReportFiles.html(java.nio.file.Paths.get("impact.html"), result, impact);
io.utililabs.jsm.report.ReportFiles.spreadsheet(java.nio.file.Paths.get("impact.xlsx"), result, impact);
```

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 9. 적용 및 복구

**이미 `-A`로 적용했다면 이 명령을 다시 실행하지 마세요.** [미리보기](#원본을-유지하고-미리보기)로 만든 계획을 나중에 원본에 반영할 때만 사용합니다. `-p` 뒤를 실제 `plan.json` 경로로 바꾸세요.

**별도 설정 없이 만든 계획 적용**

```shell
java -jar jsm.jar ap -p ".jsm/migration/plan.json"
```

**YAML로 만든 계획 적용** · 처음 사용한 설정 파일도 함께 지정하세요.

```shell
java -jar jsm.jar apply --plan ".jsm/migration/plan.json" --config migration.yml
```

적용 후 작업 저장소에서 `git diff --stat`으로 변경 파일 목록을, `git diff`로 변경 내용을 확인하세요. 적용을 되돌리려면 [원본으로 되돌리기](#원본으로-되돌리기)를 참고하세요.

<details>
<summary>Git 기존 변경·인코딩 충돌</summary>

기존 Git 변경을 허용해도 작업 트리와 스테이징 영역을 각각 검사합니다. 앞부분에 행을 추가해 줄 번호가 달라져도 원래 인덱스의 수정 행과 겹치면 `GIT_PATCH_OVERLAP`으로 적용을 중단합니다. `git diff`와 `git diff --cached`로 두 범위를 확인하세요.

Git에서 `working-tree-encoding`을 사용하면 실제 파일 인코딩과 BOM을 대조합니다. `GIT_FILTER_CONTEXT_REQUIRED`가 나오면 `git check-attr filter working-tree-encoding -- 경로`로 속성을 확인하세요.

필터나 인코딩이 원문 좌표에 미치는 영향을 확인할 수 없으면 새 폴더로 내보내 검토하세요.

</details>

<details>
<summary>부분 적용과 의존 파일 보호</summary>

`apply --plan`은 원본 해시, 실제 경로, 계획, 공유 참조와 Git 상태를 재검증합니다. 적용 전에 원본과 후보를 보호된 작업 폴더에 저장합니다. 독립적으로 확인된 범위만 적용하려면 `--allow-partial`을 명시합니다.

미리보기와 부분 적용에서는 문제 구문에 연결된 공통 조각, 호출자와 제공자 설정의 변경을 함께 제외합니다. 파일 전체에 문제가 없으면 같은 파일의 독립 구문은 포함할 수 있습니다. `--allow-dirty`는 기존 추적 파일의 스테이징·미스테이징 수정이 모두 적용할 행과 분리된 경우에만 사용합니다.

분석에 사용한 파일 인코딩으로 원문과 Git의 행 경계를 대조하고, 작업 트리에서 추가·삭제한 행을 반영해 인덱스의 변경 위치도 확인합니다. 검사 중 인덱스의 대상 항목이 변경되면 다시 계획을 생성하세요. 미추적 파일, 신규 등록, 이름 변경, 충돌, 변경 위치를 확인할 수 없는 파일은 보호합니다.

계획과 동일한 YAML 설정은 두 명령의 `-C` 또는 `--config`에 전달합니다.

한 파일에 검토가 필요한 SQL이 있어도 읽기 전용 변환 계획은 검증된 독립 변경을 함께 보여 줍니다. 스크립트에서 미변환 구문을 함께 보존하려면 문장 경계와 주석·문자열의 역할이 유지되어야 합니다. Java 및 구조화된 파일은 SQL 영역의 좌표와 비SQL 구조를 대조합니다. 검토 대상과 의존 관계가 있는 구간은 원문을 유지합니다.

</details>

<details>
<summary>적용 결과 JSON과 파일별 상태</summary>

`verify`, `apply`, `recover`, `compare`의 인자·실행 오류는 표준 출력의 JSON 객체에서 `failureStage`, `code`, `exitCode`로 확인할 수 있습니다.

`verify`, `apply`, `recover`는 표준 출력에 JSON을 쓰고, 상태 파일 위치와 처리 결과·소요 시간·종료 코드는 표준 오류에 표시합니다. `-q`로 일반 진행 표시와 요약을 숨길 수 있습니다.

`SOURCE_ANALYSIS_INCOMPLETE`는 재분석 결과를 적용할 수 없다는 뜻입니다. 실행 실패는 종료 코드 5이며, 저장 계획과의 불일치로 단정하지 않습니다.

원인이 확인되면 `ApplyResult.analysisProblem`과 상태 JSON의 `analysisProblem`에서 파일 위치, 진단 코드, 조치 방법을 확인하세요. 해당 문제를 해결하고 같은 설정으로 다시 분석합니다.

`ApplyResult.outcomeCounts.files`는 파일 키별 결과를, `outcomeCounts.statements`는 `statementOutcomes`의 구문 기록을 상태별로 집계합니다.

`outcomeCounts.sqlUnits`는 확정된 SQL 수를, `outcomeCounts.unresolved`는 SQL 수가 미확정인 기록 수를 상태별로 제공합니다. 선택된 `selectKey`와 본문은 한 기록에 SQL 2건입니다. 미확정 기록은 확인 SQL 수에 더하지 않습니다.

예를 들어 같은 매퍼에서 두 구문 중 하나만 내보내면 파일은 `EXPORTED` 1건이고 구문은 `EXPORTED` 1건과 `HELD` 1건입니다. 구문별 기록이 없는 복구 결과에서 구문 건수는 추정하지 않습니다.

`ApplyResult.fileOutcomes`와 적용 상태 JSON은 계획과 같은 파일 키를 사용합니다. `APPLIED`는 교체 완료, `EXPORTED`는 별도 폴더에 게시 완료, `ORIGINAL_VERIFIED`는 복구 후 원본 확인을 뜻합니다. 이미 원본 상태였던 파일은 `affectedFiles`에 더하지 않습니다.

`HELD`는 검토 또는 실패로 보류, `NOT_APPLIED`는 계획만 존재, `NOT_COMMITTED`는 적용이 확정되지 않은 상태입니다. `CHECK_JOURNAL`이면 현재 파일과 저널을 대조하세요. `EXCLUDED_BINARY`는 분석에서 제외된 바이너리 파일입니다.

한 파일에서 일부 구문만 적용한 경우 파일에는 실제 적용 결과가 표시됩니다.

`ApplyResult.statementOutcomes`와 적용 상태 JSON의 `statementOutcomes`는 재분석 계획 순서로 `path`, `queryId`, `line`, `column`, `sqlUnits`, 계획 판정 `planStatus`, 실제 처리 상태 `status`를 제공합니다.

같은 파일 안에서도 독립 구문은 `EXPORTED`, 보류된 구문은 `HELD`로 구분됩니다. `DEPENDENCY_ONLY`는 해당 구문에 직접 편집이 없어 공통 조각의 처리 상태를 확인해야 한다는 뜻입니다. 복구는 파일 단위로 기록하므로 구문별 결과가 없습니다.

계획을 읽지 못해 파일을 확인할 수 없는 경우 결과 목록은 비어 있습니다.

</details>

<details>
<summary>원본을 유지하고 변경 파일만 내보내기</summary>

원본을 유지하면서 변경 파일만 별도 폴더로 내보내려면 `java -jar jsm.jar ap -p .jsm/migration/plan.json -o ../migrated-jsm`을 실행합니다. 작업·참조 범위 밖의 새 폴더를 지정합니다. 내보내기 도중 예상하지 않은 경로나 파일 변경이 발견되면 결과 폴더를 게시하지 않습니다.

`EXPORT_PATH_COLLISION` 또는 `EXPORT_CONTENT_CHANGED`가 표시되면 출력 경로와 `.jsm-export-<UUID>` 임시 폴더의 외부 변경을 확인하세요. 입력이 여러 루트라면 계획의 루트 ID 아래에 각 파일의 상대 경로를 유지합니다.

</details>

### 원본으로 되돌리기

**복구를 실행하면 해당 작업으로 바뀐 파일이 적용 전 상태로 돌아갑니다.** 실행 폴더의 `application-*.json`에서 `journal` 값을 찾으세요. 아래 따옴표 안의 **경로 전체**를 그 값으로 바꿉니다. `plan.json`은 복구용 파일이 아닙니다.

**별도 설정 없이 적용한 작업 복구**

```shell
java -jar jsm.jar rec -j ".jsm/migration/write-실행ID/journal.json"
```

**YAML을 사용한 작업 복구** · 적용할 때 사용한 설정 파일을 지정하세요.

```shell
java -jar jsm.jar recover --journal ".jsm/migration/write-실행ID/journal.json" --config migration.yml
```

복구 결과의 `fileOutcomes`에서 `ORIGINAL_VERIFIED`를 확인하세요. 적용 이후 직접 편집한 파일이 있으면 복구가 보류될 수 있습니다.

<details>
<summary>복구가 중단되거나 원본이 달라진 경우</summary>

복구는 저널을 읽을 때의 해시와 파일별 복구 기록을 대조하고 첫 교체 전에 모든 대상에 보호 표시를 설정합니다. `RECOVERY_CANCELLED`가 나오면 저널과 백업을 유지하고 같은 복구 명령을 다시 실행하세요. `affectedFiles`는 이번 복구에서 교체한 파일 수입니다.

`COMMIT_CLEANUP_REQUIRED`는 적용이 확정됐지만 보호 표시 정리가 끝나지 않은 상태입니다. 이때 `recover`를 실행하면 적용 전 원본으로 돌아갑니다.

복구는 적용 전후 해시와 현재 파일을 비교합니다. `RECOVERY_REQUIRED`에서는 원인 코드가 달라도 종료 코드 6을 유지합니다. `SOURCE_ATTRIBUTES_CHANGED`이면 권한과 수정 시각을, `RECOVERY_SOURCE_CHANGED`이면 적용 이후 편집 여부를 확인하세요.

`JOURNAL_AUTHORITY_MISMATCH`이면 저널과 보호 표식을 보존하고 작업 ID를 대조하세요. 복구가 중단된 뒤 파일의 내용이 원본과 같아도 수정 시각이나 권한이 달라지면 복구 완료 처리를 보류합니다. 저널과 백업을 보존하고 기존 작업과 다른 프로그램의 변경 여부를 확인하세요.

`PREPARED:n`은 저널 순서대로 앞에서부터 최대 n개 파일의 교체를 시도했다는 뜻입니다. 범위 밖 파일의 해시가 적용 전과 다르면 복구를 중단합니다. 기존 `PREPARED` 기록은 전체 파일을 대조합니다.

`CANCELLATION_SIGNAL_FAILED`가 표시되면 취소 콜백을 바로잡고, `RECOVERY_REQUIRED`인 경우 같은 저널로 복구를 재시도하세요. 적용 후 다른 내용이 저장된 경우 `RECOVERY_REQUIRED`와 함께 충돌을 보고합니다.

POSIX 권한 해시가 있는 저널은 복구 대상의 소유자·그룹·권한도 대조합니다. 권한이 달라졌다면 저널과 백업을 보관하고 변경 주체와 의도를 확인하세요. 원본 교체 전 백업과 후보 파일의 해시를 각각 대조합니다. `WRITE_SPACE_INSUFFICIENT`이면 백업과 원본이 있는 각 장치의 여유 공간과 할당량을 확인하세요.

`WRITE_STORE_READ_ONLY`이면 해당 장치의 쓰기 권한을 확인하세요. `STAGED_SOURCE_CHANGED`이면 교체용 임시 파일이 변경된 상태입니다. 자동으로 다시 적용하지 말고 저널과 원본을 보존한 상태에서 동시 작업을 확인하세요.

분석 크기 한도를 높여도 원본 교체용 백업·후보·저널은 각각 16 MiB 이내여야 합니다. 복구 완료 전에는 모든 대상 파일의 원본 해시를 다시 확인합니다.

`cleanupCode`가 `SOURCE_LOCK_RELEASE_FAILED`이면 `status`, `journal`, `affectedFiles`로 이미 확정된 파일 상태를 확인하세요. 잠금 해제 오류는 종료 코드 5이며 복구가 필요하면 6이 우선합니다.

`defectSignature`는 원문이 포함되지 않은 내부 오류 식별자입니다.

</details>

<details>
<summary>파일 권한·메모리·원자적 교체 점검</summary>

결과 폴더는 POSIX에서 소유자 전용 권한을 사용합니다. Windows ACL에서는 실행 계정에만 접근을 허용하고 파일과 하위 폴더에 권한을 상속하는지 확인합니다. `PRIVATE_OUTPUT_PERMISSIONS_UNAVAILABLE`이 발생하면 해당 권한을 지원하는 로컬 저장소를 선택하세요.

`INPUT_MEMORY_LIMIT` 또는 `PATCH_MEMORY_LIMIT`이면 단일 버퍼가 JVM 최대 힙의 1/8을 초과합니다. 예를 들어 `java -Xmx2g -jar jsm.jar`로 실행하면 이 기준은 256 MiB입니다. 파일별 입력 한도와 패치 한도도 각각 적용됩니다.

해당 입력을 나누거나 사용 가능한 메모리를 확인한 뒤 힙 크기를 조정하세요.

`java -jar jsm.jar doctor --source . --format json`의 `source[1].inPlaceProvider`는 지정 폴더 또는 파일의 상위 디렉터리를 점검한 결과입니다.

`AVAILABLE`은 Windows 로컬 고정 NTFS 또는 보안 디렉터리 연산과 POSIX 속성을 지원하는 경로라는 뜻입니다. Windows에서는 상위 디렉터리를 고정하고 파일 ID와 링크 수를 확인합니다. 재분석 지점, 하드 링크, 추가 데이터 스트림, 교체 시 소유자나 접근 권한이 달라지는 파일은 보호합니다.

실제 권한과 파일별 안전 조건은 적용 시 다시 검사합니다. `NOT_CHECKED`는 입력 오류로 검사하지 못한 경우, `UNCONFIRMED`는 환경을 확인할 수 없는 경우입니다. 이 항목은 읽기 전용 분석의 `ok`와 별개입니다.

`ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE`은 파일시스템에서 디렉터리 기준 원자적 교체를 확인할 수 없음을 뜻합니다. 이 경우 파일 수정 없이 검토 결과를 반환합니다.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 10. 오류 해결

먼저 마지막 실행 결과에서 `code`를 찾으세요. 보고서가 있다면 같은 실행 폴더의 `report.html`에서 관련 파일과 SQL ID를 확인하세요.

> [!WARNING]
> **`RECOVERY_REQUIRED` 또는 종료코드 6**이면 추가 적용을 중지하세요. 백업과 저널을 보존한 뒤 [원본 복구 절차](#원본으로-되돌리기)를 따르세요.

| 증상 또는 코드 | 먼저 해볼 일 |
| --- | --- |
| Java 버전·클래스 오류 | [실행 환경 확인](#실행-확인이-필요할-때)에서 Java와 JAR 버전을 확인하세요. |
| 한글이 깨지거나 BOM이 충돌함 | [인코딩 예제](#상황별-명령-복사하기)에서 실제 파일의 문자셋을 지정하세요. 콘솔만 깨지면 HTML 보고서를 여세요. |
| 폴더나 출력 경로 오류 | `doctor`로 입력을 점검하고 `-o`에는 아직 없는 새 경로를 쓰세요. |
| 원본 파일이 그대로임 | `-A` 사용 여부와 [변환 상태](#변환-상태-읽기)를 확인하세요. 진행률 100%는 파일 반영 여부를 뜻하지 않습니다. |
| `SOURCE_CHANGED` 또는 계획 불일치 | 편집과 동기화를 끝내고 [새 계획](#원본을-유지하고-미리보기)을 만드세요. |
| Git 변경과 충돌 | `git diff`와 `git diff --cached`로 기존 수정을 확인하세요. [Git 보호 조건](#9-적용-및-복구)을 참고하세요. |
| 공통 SQL을 찾지 못함 | 매퍼의 namespace와 ID를 확인하고 [참조 폴더](#상황별-명령-복사하기)를 지정하세요. |
| 타입·세션 정보 부족 | [로컬 스키마](#7-로컬-스키마와-계획-검증)와 [DB별 설정](#문자열과-바인딩-경계)을 확인하세요. |
| 대상 문법이나 버전 제약 | [규칙 조회](#규칙-조회)에서 적용 조건을 확인하고 실제 DB 버전을 지정하세요. |
| `OFFLINE_ONLY` | DB 접속 설정과 드라이버 옵션을 지우고 로컬 DDL 또는 스키마 JSON을 사용하세요. |
| 파일·메모리 한도 도달 | [자원 제한](#자원-제한)에서 해당 한도를 확인하고 입력 범위를 조정하세요. |

[↑ 작업별 목차](#기능별-바로가기)

## 11. 아키텍처와 보안

| 구성 요소 | 처리하는 정보 | 다음 단계에 전달하는 결과 |
| --- | --- | --- |
| 파일 추출기 | SQL 파일, 매퍼 XML, Java 문자열, 선언된 사용자 형식 | 쿼리 ID, SQL 범위, 원본 파일의 바이트 좌표와 escape 매핑 |
| DB별 프로필 | 원본·대상 DB의 버전, 문법, 타입과 함수 규칙 | 각 방언의 해석 조건과 대상에서 표현할 수 있는 범위 |
| 공통 SQL 엔진 | 공백·주석까지 담은 구문 트리(CST), 구문 분석 결과(AST), 스키마·바인딩 근거 | 원문 좌표와 연결된 의미 모델(IR), 결과 계약, 변경 후보 |
| 검증기 | 대상 방언으로 다시 파싱한 SQL과 원본 계약 | 반환값·타입·바인딩·실행 경계 대조 결과, 필요한 검토 사유 |
| 패치와 보고서 | 검증 결과, 파일 해시, 변경할 바이트 범위 | 변경 계획, 명시 적용 시 백업·복구 정보 |

CLI와 Java API는 동일한 엔진을 호출합니다. 파일 추출기는 DB 프로필과 독립적이며 SQL 원문은 파일에서 읽습니다. 선택 입력인 스키마 자료와 JAA 호출 정보는 해당 쿼리의 의미를 판단하는 근거로 사용합니다. [아키텍처 그림](../README.md#아키텍처)

### 파일과 데이터 보호

입력은 신뢰하지 않으며 XML 외부 entity, YAML 위험 태그, 경로 탈출, 임의 실행 및 보고서 injection을 제한합니다. 기본 네트워크 전송 및 telemetry는 없습니다. 계획·백업·명시 diff에는 원문이 포함될 수 있으므로 로컬 최소 권한으로 관리하고 공유 전 비밀 포함 여부를 확인하세요.

복구가 필요한 작업의 journal과 backup은 삭제하지 마세요. 기본 `.jsm` 폴더는 탐색에서 제외됩니다. 사용자 지정 결과 폴더는 작업·참조 경로 밖에 두세요.

JSM이 생성하는 계획·보고서·저널·백업 및 별도 출력 파일은 POSIX에서 소유자 읽기·쓰기 권한만, Windows ACL에서는 실행 계정 전용 권한을 요청합니다. Java API에 직접 전달하는 출력 스트림은 호출자가 접근 권한을 관리합니다. 보관 기간은 조직의 복구 기한과 감사 정책에 맞춰 정합니다.

JSM은 보관 기한이 지나도 자동 삭제하지 않습니다. 적용 결과를 확인하고 복구 및 감사가 끝나면 실행 ID와 경로를 대조한 뒤 해당 실행 폴더만 조직의 보안 삭제 절차로 제거하세요. `write-<UUID>`의 원본·후보와 저널은 함께 관리합니다.

다른 실행의 잠금과 복구 기록을 담는 `.jsm/write-coordination`은 일괄 삭제하지 마세요.

<details>
<summary>로컬 경로·외부 엔티티·DTD 처리</summary>

작업·참조·설정·계획·결과 경로에는 기본 파일시스템의 로컬 경로를 사용하세요. Windows UNC 입력은 파일 조회 전에 거부합니다.

Java API에서 ZIP 등 다른 파일시스템의 경로를 받으면 `LOCAL_PATH_REQUIRED`와 입력 순번(예: `<source-1>`, `<reference-1>`)을 표시하고 독립적인 로컬 파일 분석을 계속합니다. 적용 전에 해당 입력을 로컬 경로로 교체하세요.

드라이브 문자에 연결된 공유나 네트워크 마운트는 운영 환경에서 구분해 주세요.

XML의 외부 엔티티와 DTD를 내려받지 않습니다. XInclude가 있는 문서는 외부 경로나 대체 본문을 해석하지 않고 `XML_XINCLUDE_DISABLED`로 보호합니다.

표준 MyBatis DTD의 HTTP 주소를 HTTPS로 옮기려면 YAML에 `source.mybatis-dtd: https`를 지정하거나 Java의 `myBatisDtdHttps(true)`를 사용하세요. 표준 공개 ID와 로컬 DTD 리소스를 대조한 뒤 시스템 주소 범위만 수정합니다.

XML 선언의 인코딩은 실제 파일의 인코딩과 일치해야 합니다. [MyBatis XML 설정](https://mybatis.org/mybatis-3/configuration.html)

</details>

### 프레임워크별 처리

<details>
<summary>Spring JDBC와 Hibernate</summary>

Spring JDBC의 단일 열 반환 클래스와 두 인자 RowMapper 람다는 JDBC 조회와 같은 열 순번·이름·타입·NULL 기준으로 확인합니다. JDBC 배치의 clearParameters는 현재 인자를, clearBatch는 실행 대기 중인 행을 지웁니다. 이미 실행한 행의 계약은 두 경우 모두 유지됩니다.

Spring JDBC의 순번 인자는 `SqlParameterValue` 또는 값 배열과 JDBC 타입 배열을 함께 분석합니다. `batchUpdate`에서는 `JdbcTemplate`의 행 목록과 `NamedParameterJdbcTemplate`의 이름 기반 배열을 행별로 대조합니다.

`Arrays.asList(rows)`에 전달하는 `Object[][]`도 초기화부터 호출까지 변경 없이 추적합니다. 이름 기반 값에는 `addValue`의 JDBC 타입 인자 또는 `SqlParameterValue`를 사용하세요. 행마다 인자 수나 타입이 다르거나 배열의 변경·공유로 전달값이 불분명하면 원문을 유지합니다.

[Hibernate Session](https://docs.hibernate.org/orm/6.6/userguide/html_single/)의 `createNativeQuery`에서는 `:id`, `?1`, `?` 중 한 가지 표기만 사용하세요. 반복된 파라미터는 SQL의 각 위치와 `setParameter`를 대조합니다.

제공자가 불명확한 EntityManager의 번호형·이름형 표기는 검토가 필요합니다.

Spring NamedParameterJdbcTemplate은 [MapSqlParameterSource](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/jdbc/core/namedparam/MapSqlParameterSource.html)의 `addValue("id", id, java.sql.Types.INTEGER)`처럼 명시한 타입과 실제 인자 타입을 대조합니다.

Map으로 전달할 때는 `java.util.Collections.singletonMap("id", new org.springframework.jdbc.core.SqlParameterValue(java.sql.Types.INTEGER, id))`처럼 JDBC 타입을 지정하세요.

같은 지역 변수를 여러 쿼리에 전달하면 각 호출 시점까지의 변경과 해당 SQL의 파라미터 순서를 대조합니다. 지역 `HashMap`과 `LinkedHashMap`은 생성 시 전달한 맵 및 `put`, `putAll`, `clear`를 호출 순서대로 분석합니다.

각 분기에서 필요한 키와 JDBC 타입이 일치해야 하며 별칭을 만들거나 분석할 수 없는 메서드에 맵을 넘기면 해당 호출을 검토 대상으로 남깁니다.

</details>

<details>
<summary>JPA 네이티브 SQL과 Spring Data</summary>

JPA native SQL의 `?`는 같은 실행 경로에 있는 `setParameter(int, value)`와 연결합니다. Java 값의 타입과 SQL `CAST`가 함께 확인될 때 바인딩을 보존하며, 공급자별 named 및 번호가 붙은 native 파라미터에는 실행 프로필 근거가 필요합니다.

MyBatis 애너테이션은 명시 타입·TypeHandler와 마커 순서를 대조합니다. 기본 언어 드라이버의 `@Select`, `@Insert`, `@Update`, `@Delete`에서 `<script>`로 시작하는 SQL은 XML 동적 분기별로 분석합니다.

배열 원소 사이에는 공백이 들어가며 Java의 `+` 연결에는 공백을 추가하지 않습니다. 조각 참조, 별도 언어 드라이버, 리터럴 경계를 가로지르는 변경은 원문을 유지하고 검토 사유를 표시합니다.

[Jakarta Persistence 위치 파라미터](https://jakarta.ee/specifications/persistence/3.2/jakarta-persistence-spec-3.2.pdf#page=90)

Spring Data `@Query(nativeQuery = true)`와 `@NativeQuery`는 SQL을 분석합니다. 페이지 조회에 `countQuery`가 선언돼 있으면 본문과 함께 변환 계획을 확인합니다. Criteria·QueryDSL·메서드명 기반 조회에서 생성 SQL을 확인해야 하는 경우 호출 위치를 보고합니다.

QueryDSL의 `JPASQLQuery`와 SQL·JPA 조회 상위 타입도 선언과 호출 체인을 대조합니다. 메모리 컬렉션에도 쓰이는 `Fetchable` 선언만으로는 DB 호출로 분류하지 않습니다. QueryDSL SQL의 삽입·병합·수정·삭제는 배치 및 생성 키 반환 호출까지 추적합니다.

실행 위치에서 생성 SQL과 반환 키 타입을 확인하세요. 컬럼 정의, 키 생성 방식, 사용자 타입, 잠금 및 `persistence.xml`의 방언 설정은 대상 DB의 실행 계약을 확인한 뒤 조정하세요.

[Spring Data JPA 쿼리 메서드](https://docs.spring.io/spring-data/jpa/reference/jpa/query-methods.html) · [Jakarta Persistence](https://jakarta.ee/specifications/persistence/3.2/jakarta-persistence-spec-3.2)

</details>

<details>
<summary>Java 버전과 SQL Provider</summary>

Java 소스는 JSM 실행 JDK와 독립적으로 Java 21까지의 표준 문법으로 분석합니다. `switch`에서 여러 `case`가 한 `yield`를 공유하면 한 SQL 경로로 집계합니다. `throw`로 끝난 경로는 값을 반환하지 않습니다.

지역 변수 대입에서 `default`가 없으면 기존 값도 JDBC로 전달될 수 있어 초기값까지 범위를 검사합니다. `JAVA_PARSE_INCOMPLETE`가 표시되면 앞 구문의 괄호와 따옴표, 미리 보기 기능이나 이후 버전 문법 사용 여부를 확인하세요.

`switch`로 JDBC 인자를 선택하면 각 반환 경로의 타입·길이·정밀도를 확인합니다. 한 분기라도 확인되지 않으면 공통 변경을 보류합니다.

`@SelectProvider`, `@InsertProvider`, `@UpdateProvider`, `@DeleteProvider`는 같은 Java 파일에서 `type` 또는 `value`와 `method`로 공급자를 찾습니다. 메서드 이름을 생략하면 `provideSql`을 확인합니다. 공급자 코드를 실행하지 않습니다.

인자가 여러 개이면 매퍼와 공급자 양쪽에 같은 `@Param` 이름과 타입을 지정하세요. 예를 들어 매퍼의 `@Param("k") String id, @Param("f") boolean mode`는 공급자의 `@Param("f") boolean flag, @Param("k") String key`와 연결됩니다.

이름을 생략한 단일 인자는 양쪽 타입이 같아야 합니다. `MAPPER_ARGUMENT_NAME_REQUIRED`가 나오면 SQL의 `#{...}` 이름을 매퍼의 `@Param`과 대소문자까지 맞추세요. 예를 들어 위 매퍼에서는 `#{k}` 또는 `#{param1}`로 첫 번째 인자를 읽습니다.

공급자의 지역 변수명 `key`는 매퍼 인자 이름으로 등록되지 않습니다. 인자가 없거나 매퍼와 같은 스칼라 인자를 받는 공개 정적 String 메서드에서 직접 반환한 문자열, 지역 문자열 연결, 삼항식, 중첩된 `if/else`와 조기 반환을 분석합니다.

`switch` 문에서는 반환문을 공유하는 연속 레이블과 분기별 직접 반환을 구분합니다. JDBC와 공급자의 `switch` 식은 `default`를 포함하고 각 분기가 문자열 식이나 단일 `yield`로 끝날 때 반환값을 분석합니다. 실행 중에만 결정되는 조각이 있으면 공유 SQL 전체를 보류합니다.

재대입이 없는 같은 변수의 boolean 조건이나 NULL 검사가 반복되면 조기 반환과 앞선 분기를 반영해 가능한 조합만 분석합니다. 필드나 메서드 호출의 결과는 매번 달라질 수 있습니다.

공유 공급자에서 `BIND_HANDLER_TYPE_CONFLICT`가 발생하면 해당 매퍼 인자의 Java 타입과 TypeHandler 입력 타입을 확인하세요. `SHARED_PROVIDER`는 같은 공급자를 사용해 함께 보류된 호출입니다.

여러 반환문에서 공통 문자열을 참조하면 모든 사용처가 반환 SQL의 일부이고 같은 편집에 동의할 때만 변경합니다. 분기 조건이나 다른 코드에서 그 문자열을 읽으면 원문을 유지합니다. 동일한 공급자에 연결된 매퍼가 같은 변경을 요구하면 원문 한 곳만 수정합니다.

같은 파일에서 공급자의 클래스 리터럴로 메서드를 조회하면 이름을 대조합니다. 공급자 메서드와 일치하거나 이름을 확정할 수 없으면 `JAVA_PROVIDER_REFLECTION_REQUIRED`로 안내합니다. 외부 클래스, 오버로드, 실행 시 조립되는 SQL은 공급자와 호출 위치를 함께 검토하세요.

</details>

<details>
<summary>MyBatis databaseId와 DB별 매퍼 선택</summary>

MyBatis 매퍼의 `databaseId`나 `_databaseId` 분기를 옮기려면 배포 환경에서 실제로 선택되는 양쪽 ID를 확인하세요. 기존 YAML의 `source` 아래에 다음과 같이 한정된 매퍼 ID를 등록합니다.

Java API에서는 `MigrationRequest.Builder.mapperDatabaseIds(statement, source, target)`을 사용합니다. 대상 ID가 이미 다른 분기를 선택하거나 공통 조각의 생성 SQL이 달라지면 검토합니다.

[MyBatis databaseIdProvider](https://mybatis.org/mybatis-3/configuration.html#databaseIdProvider) · [MyBatis 동적 SQL](https://mybatis.org/mybatis-3/dynamic-sql.html)

```yaml
source:
  mapper-database-ids:
    fixture.Query.one:
      from: read-sql
      to: read-pg
```

예를 들어 `test="('src' eq _databaseId or _databaseId == 'legacy') and _databaseId != 'other'"`에서 원본 ID가 `src`라면 해당 리터럴만 변경합니다.

양쪽 ID가 확정되면 `_databaseId != null and _databaseId.equals('src')`와 `'src'.equals(_databaseId)`도 같은 방식으로 처리합니다. 다른 비교에 대상 ID가 이미 쓰였거나 사용자 메서드 호출처럼 정적으로 판별할 수 없는 조건이 섞여 있으면 해당 문장을 보호합니다.

같은 리소스에 있는 기본 선언과 DB별 선언은 선택 우선순위를 대조합니다. 선택 범위 밖 선언은 `INACTIVE_VENDOR`로 표시되며 원문에 남습니다. `selectKey`는 원본 `databaseId`에 맞는 선언을 우선 선택하고 해당 선언이 없으면 공통 선언을 사용합니다.

선택된 선언과 본문 DML을 함께 검증하며 다른 선언은 그대로 둡니다. 키 조회의 반환 계약은 해당 SQL과 바인딩에서 확인하며 다른 구문의 분석 결과를 대신 사용하지 않습니다. 키 조회의 `if`·`choose` 분기는 각 경로에서 정확히 한 행과 선언된 키를 반환해야 합니다.

한 행으로 제한해도 결과가 비어 있을 수 있으면 검토가 필요합니다. `SqlEngine.requireSingleKeyPair`에 전달한 대상 SQL은 대상 방언으로 다시 분석해 허용한 변경 구간과 주석 위치·내용까지 확인합니다. 한 경로라도 반환 타입이나 원문 변경 위치가 맞지 않으면 키와 본문을 함께 보호합니다.

대상 전용 선언과 충돌하거나 같은 ID가 중복되면 수정하지 않습니다. `BEFORE`로 생성한 값은 본문 입력에 반영되므로 쓰기 가능한 객체나 Map을 전달하세요.

키 조회의 `#{seed, jdbcType=INTEGER, typeHandler=org.apache.ibatis.type.IntegerTypeHandler}` 같은 입력은 키를 만들기 전의 호출자 근거로 확인합니다.

키 조회의 읽기 결과와 `keyProperty`, `keyColumn`, `resultType`, `BEFORE`·`AFTER` 순서가 일치해야 계획에 반영됩니다. [MyBatis 매퍼 XML](https://mybatis.org/mybatis-3/sqlmap-xml.html)

</details>

<details>
<summary>iBATIS와 MyBatis 생성 키·DB 공급자</summary>

iBATIS 2.3.4.726은 SQL 텍스트의 개행과 탭을 공백으로 바꿉니다. `--` 뒤의 다음 줄까지 주석이 되거나 물음표가 실제 바인딩 위치에서 사라지면 `IBATIS_TEXT_NORMALIZATION_REQUIRED`로 변경을 보류합니다. 적용 전에 생성된 SQL과 바인딩 순서를 함께 확인하세요.

iBATIS 2의 `insert`에서 `<selectKey keyProperty="id" resultClass="int" type="pre">`는 본문 실행 전에 키를 전달합니다. `type="post"`는 본문 실행 후에 키를 읽습니다.

`type`이 없으면 앞선 직접 텍스트나 CDATA에 공백 이외의 문자가 있을 때 사후 조회로 처리합니다. `include` 태그 자체는 직접 텍스트로 세지 않습니다. 선택한 키 조회와 삽입문은 두 SQL로 집계하며 둘 중 하나가 검증에 실패하면 둘 다 원문을 유지합니다.

MyBatis `selectKey`가 한 행에서 여러 숫자 키를 반환할 때는 예를 들어 `resultType="map" keyProperty="id,revision" keyColumn="Key,Rev"`로 지정합니다. 열 순서가 달라도 `Key`는 `id`에, `Rev`는 `revision`에 연결됩니다.

중첩 속성에 여러 키를 기록할 때는 `keyProperty="row.id,row.revision" keyColumn="Key,Rev"`처럼 각 반환 열을 명시합니다. 속성과 열 이름을 쉼표로 구분하고 앞뒤 공백을 넣지 마세요. `keyColumn`을 생략하면 각 속성 이름을 반환 열 이름으로 사용합니다.

`BEFORE`에서 확인한 값 범위만 본문에 전달하며 `AFTER`에서는 기존 입력을 사용합니다.

표준 `DB_VENDOR` 공급자는 로컬 스키마 JSON의 제품명 또는 `migration.from-jdbc-product`, `migration.to-jdbc-product`로 명시한 실제 제품명과 `<mapper resource="...">` 경로로 선택 범위를 확인합니다.

리소스가 누락되거나 여러 파일과 일치하면 매퍼를 공유하는 설정까지 변경을 보류합니다. 독립된 설정의 분석은 계속됩니다. `MAPPER_RESOURCE` 참조의 행·열은 해당 `<mapper>` 선언을 가리킵니다. 후보가 여러 개면 리소스 경로를 구체화하세요.

같은 매퍼에 서로 다른 DB 선택 설정이 연결되면 두 설정과 관련 매퍼를 함께 검토해야 합니다. Java API는 `jdbcProductNames("Microsoft SQL Server", "PostgreSQL")`로 제품명을 제공합니다. 선언한 제품명이 스키마 JSON과 다르면 관련 매퍼를 검토 대상으로 남깁니다.

대상 제품에 같은 ID가 필요하면 관련 매퍼와 설정을 함께 검증합니다. 대상 제품명이 기존 매핑과 충돌하거나 관련 매퍼를 확인할 수 없으면 해당 그룹을 검토합니다.

[MyBatis databaseIdProvider](https://mybatis.org/mybatis-3/configuration.html#databaseIdProvider)

</details>

<details>
<summary>JDBC 타입과 setObject</summary>

Java에서는 분기와 재대입에서 JDBC 실행 위치까지 도달한 값을 추적합니다. `PreparedStatement`가 반환하는 열의 타입을 확인할 수 없으면 `COLUMN_TYPE_OR_ORIGIN_REQUIRED`가 표시됩니다. 원본과 대상의 테이블 정의를 제공한 뒤 다시 분석하세요.

`new BigInteger("4ce", 16)`은 1230이며 이를 `new BigDecimal(digits, 2)`에 전달하면 `12.30`이 됩니다. `toBigInteger()`로 소수부를 버린 경우와 `toBigIntegerExact()`에서 예외가 발생하는 경우를 구분합니다.

`BigDecimal.valueOf(125L, 2)`는 소수 두 자리의 1.25로 분석합니다. `MathContext`는 유효 자릿수, `setScale`은 소수 자릿수에 적용됩니다.

예를 들어 `new BigDecimal("12.3049", new MathContext(4))`의 `toPlainString()` 결과는 `12.30`입니다. Java 코드가 지정한 반올림 방식을 따릅니다.

분기별 설정이 충돌하거나 0으로 나누기, `UNNECESSARY`에서 반올림이 필요한 경우처럼 예외가 가능하면 원본을 유지합니다.

`int type = java.sql.Types.TIMESTAMP;`처럼 지역 변수로 JDBC 타입을 전달할 수 있습니다. `setObject`의 `SQLType` 인자는 `java.sql.JDBCType` 상수까지 추적합니다. 분기별 타입이 다르거나 상수의 출처가 확인되지 않으면 원문을 유지합니다.

JDBC [PreparedStatement.setObject](https://docs.oracle.com/en/java/javase/21/docs/api/java.sql/java/sql/PreparedStatement.html)에서 대상 타입을 `DECIMAL` 또는 `NUMERIC`으로 지정하면 네 번째 인자가 소수 자릿수입니다.

세 인자 호출의 기본값은 0입니다. 예를 들어 `12.30`을 전달할 때 `setObject(1, price, Types.DECIMAL, 2)`는 값의 자릿수와 일치합니다. 인덱스나 자릿수가 분기마다 다르면 검토가 필요합니다.

같은 블록에서 순차적으로 사용하는 지역 정수 변수는 `slot++`의 증가 전 값과 `++slot`의 증가 후 값을 구분합니다. 조건부 증가 이후 번호가 불분명하면 확정 가능한 값으로 재대입한 시점부터 다시 추적합니다.

테이블 생성과 열 추가에서 `VARBINARY(n)`의 바이트 수와 후행 0, NULL 허용 여부를 확인합니다. 검증한 `CREATE TABLE`과 `ALTER TABLE … ADD`는 같은 스크립트의 뒤따르는 외래 키 선언과 조회, `INSERT … SELECT` 등에서 참조할 수 있습니다.

CREATE·ALTER·COMMENT·SELECT·WITH와 선언 뒤의 INSERT·UPDATE·DELETE·MERGE가 대상입니다. 스크립트 중간에 트랜잭션이나 세션 경계가 있으면 앞 구간의 선언은 그 구간에서만 사용합니다.

`DDL_SCRIPT_SCOPE_REQUIRED`가 나오면 경계 뒤의 스키마를 확인하고 해당 구간을 별도로 분석하세요. 쓰기 대상에는 별도 `writeContracts` 근거가 필요합니다. DML 뒤에 CREATE·ALTER가 나오면 스크립트 내부의 선언을 전파하지 않습니다.

객체 이름 매핑을 설정해도 원본의 후속 문장에서는 원래 테이블과 열 이름을 사용하세요. 외부 스키마가 있으면 기존 테이블에 열을 추가할 수 있습니다. 기존 객체를 같은 이름으로 다시 만들거나 검색 순서를 바꾸는 선언은 검토 대상으로 표시합니다.

원본과 대상의 선언은 각각 문장 순서대로 해석하며, 선언에 의존하는 변경은 함께 보호합니다. 외부 객체나 바인딩, 시계, 시퀀스에 의존하지 않는 뷰는 외부 DDL 또는 앞선 CREATE VIEW 선언에서 열 이름과 순서, 타입을 가져옵니다. 뷰를 기본 테이블로 간주해 열을 추가하지 않습니다.

예를 들어 `VARBINARY(4) NULL DEFAULT 0x00FF00`은 3바이트의 기본값으로, 양 끝의 0 바이트와 열 용량을 구분해 대조합니다.

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/binary-varbinary.html)과 [MariaDB](https://mariadb.com/docs/server/reference/data-types/string-data-types/varbinary)는 각각 기준 버전에서, [SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/statements/set-ansi-padding-transact-sql?view=sql-server-ver16)는 2017 이상에서 저장 조건을 대조합니다.

SQL Server의 직접 삽입이 [1,000행 한도](https://learn.microsoft.com/en-us/sql/t-sql/queries/table-value-constructor-transact-sql?view=sql-server-ver16)를 넘으면 각 행의 타입과 중복을 보존할 수 있는 경우 단일 `INSERT … SELECT … UNION ALL`로 변환합니다.

JDBC의 `setBytes`와 `setObject`에서 `VARBINARY`로 전달하는 `byte[]`는 배열 내용 대신 가능한 길이와 NULL 경로를 분석합니다. Java API에서는 `BindContract.binaryBytes(1, 4)`로 1~4바이트 범위를 지정합니다.

매퍼에 원시 배열용 `ByteArrayTypeHandler`를 명시했다면 MyBatis의 `javaType=_byte[]`와 iBATIS의 `javaType=[B`를 구분하세요. MyBatis에서 `javaType=byte[]`는 `Byte[]`를 뜻합니다. 빈 배열은 NULL과의 구분을 확인할 수 있도록 검토 대상으로 표시합니다.

</details>

<details>
<summary>숫자·날짜·시간·Java 변수 추적</summary>

`setBigDecimal`에 전달되는 NULL 분기와 Java에서 메서드를 호출하기 전에 값이 null일 수 있는 경우를 구별합니다.

`setString`에 전달하는 `BigDecimal`의 `toPlainString()`, `toString()`, `toEngineeringString()`은 실제 표기와 후행 0을 기준으로 길이를 확인합니다.

예를 들어 `BigDecimal.valueOf(1L, 7)`은 `toPlainString()`에서 `0.0000001`, `toString()`에서 `1E-7`을 반환합니다.

Java에서 `DateTimeFormatter.ofPattern("uuuuMMdd HHmmss.SSSSSS")`처럼 숫자 필드로 구성한 날짜·시간 포맷은 입력 분기별로 파싱 후 같은 포맷으로 다시 출력해 비교합니다. 달력 보정으로 원문이 바뀌거나 JDBC 전달 시 소수 초가 손실되는 경우에는 원문을 유지합니다.

Java에서 먼저 문자열을 만들면 실제 출력 필드와 길이를 기준으로 바인딩을 분석합니다. 예를 들어 `HH:mm`은 분까지만 전달합니다. `ISO_WEEK_DATE`의 주 기준 연도와 `ISO_ORDINAL_DATE`의 달력 연도는 구별합니다.

`Instant.parse`, `ofEpochSecond`, `ofEpochMilli`, `toInstant`로 만든 시점은 `LocalDateTime.ofInstant(i, ZoneOffset.UTC)`처럼 명시적인 고정 시차를 적용한 경우에 지역 시각으로 추적합니다. 음수 epoch도 같은 기준을 사용합니다.

`OffsetTime`은 고정 시차 변경으로 자정을 넘어가도 날짜를 추가하지 않으며, `toLocalTime()` 이후의 소수 초를 JDBC TIME 정밀도와 대조합니다. 시스템 기본 시간대나 실행 시각에 의존하면 변환을 보류합니다.

Java에서 고정 오프셋이 확인된 [OffsetDateTime](https://docs.oracle.com/javase/8/docs/api/java/time/OffsetDateTime.html)을 지역 날짜·시각으로 명시적으로 바꾸는 경우 각 분기의 오프셋과 원래 시각을 함께 추적합니다.

예를 들어 `2024-03-01T00:15+05:30`을 `withOffsetSameInstant(ZoneOffset.UTC)`로 바꾸면 2월 29일 18시 45분이 됩니다. `withOffsetSameLocal(ZoneOffset.UTC)`는 3월 1일 00시 15분을 유지합니다.

JVM 기본 시간대를 추정하거나 시간대가 있는 JDBC 값을 임의로 지역 시각으로 변환하지 않습니다.

Java의 `LocalDate`, `LocalTime`, `LocalDateTime`에서 필드 변경과 시간 단위 연산을 거친 값은 바인딩 시점의 범위와 정밀도로 검사합니다.

`ofEpochDay`, `ofYearDay`, `ofSecondOfDay`, `ofNanoOfDay`와 `Month` 상수를 사용한 생성식, `with(ChronoField, 값)`의 날짜·시각 필드 대입도 입력값이 확인되면 반영합니다.

예를 들어 `stamp.withNano(1000)`은 소수 초 6자리가 필요하고 `stamp.withNano(1)`은 9자리가 필요합니다. 분기 중 하나라도 유효하지 않은 날짜를 만들거나 대상의 정밀도를 초과하면 해당 SQL을 유지합니다.

JDBC에서 `clearParameters()`를 호출한 분기에는 이전 바인딩이 남지 않습니다. 다른 분기는 기존 값과 새 대입을 함께 추적합니다. 예를 들어 앞에서 2번 인자를 지정했고 한 분기만 초기화한다면 그 분기에서 2번 인자를 다시 설정해야 합니다. 실행 시점에 필요한 인자가 빠진 경로가 있으면 SQL을 유지합니다.

Java 지역 변수에 `if`와 `else if`로 값을 대입하면 바인딩 호출까지 도달하는 각 분기의 값을 확인합니다. 대입하지 않는 분기는 기존 값을 유지하고, 호출 전에 `return`이나 `throw`로 종료되는 분기는 이후 호출의 인자 후보에서 제외합니다.

Java에서 바인딩 값을 계산할 때 `/`와 `%`, [Math](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Math.html) 및 `StrictMath`의 내림·올림 연산을 구분합니다.

예를 들어 `-3 / 2`는 -1이고 `Math.floorDiv(-3, 2)`는 -2입니다. 0으로 나누거나 `Exact` 계열 호출이 오버플로로 실패할 수 있는 경로는 안전한 바인딩 근거로 사용하지 않습니다.

</details>

### SQL 변환 규칙

[조회와 정렬](#조회와-정렬) · [테이블과 키](#테이블과-키) · [함수와 타입](#함수와-타입) · [스크립트와 주석](#스크립트와-주석)

#### 조회와 정렬

<details>
<summary>스칼라 서브쿼리와 값 범위</summary>

스칼라 서브쿼리는 행이 없으면 SQL `NULL`을 반환합니다. 같은 값이 두 행에서 나오더라도 한 행으로 간주하지 않습니다. `COALESCE`의 인자로 사용한 상수 조회는 리터럴과 상수 조건으로 0행 또는 1행을 증명하고 외부 참조·바인딩·부작용이 없을 때 반복 평가할 수 있습니다.

`TRIM`, `SUBSTR` 같은 상위 함수에는 실제로 읽을 수 있는 문자열의 길이와 값 범위만 전달합니다. 상관 `EXISTS`는 분기별로 행이 남는지를 확인합니다. `OFFSET`이 있으면 `UNION`의 중복 제거가 끝난 뒤에 남는 행을 기준으로 판단합니다.

JDBC 문자열, JPA `@NamedNativeQuery`와 ORM XML의 `named-native-query`, MyBatis·iBATIS 매퍼가 같은 SQL 관계 모델을 사용합니다. 비재귀 CTE와 파생 테이블의 컬럼은 선언한 순서로 읽으며, 상관 서브쿼리의 컬럼은 해당 별칭의 범위에 연결합니다.

`SELECT *`에는 양쪽 스키마의 컬럼 순서가 필요합니다.

[Jakarta Persistence의 NamedNativeQuery](https://jakarta.ee/specifications/persistence/3.1/apidocs/jakarta.persistence/jakarta/persistence/NamedNativeQuery.html)

`CAST(LEAST(v, k) AS DECIMAL(8,2))`와 `GREATEST`는 같은 타입의 정확한 수치 인자 2~64개를 비교합니다.

예를 들어 `CAST(LEAST(GREATEST(v, k), NULLIF(k, v)) AS DECIMAL(8,2))`에서는 같은 DECIMAL 타입인 입력의 중간 결과와 NULL 처리도 각각 확인합니다. 인자 순서, NULL 처리, 대상 버전과 반환 범위를 확인합니다.

PostgreSQL과 SQL Server 2022 이상은 NULL 인자를 건너뛰므로 NULL을 전파하는 DB로 옮길 때는 모든 인자가 비NULL인지 확인하세요. Tibero는 이 비교에 비NULL 근거가 필요합니다.

숫자 `NULLIF(v, k)`는 두 인자의 타입과 반복 평가 안전성을 확인합니다. 같은 행에서 v와 k가 같으면 결과는 NULL입니다. k가 NULL이면 v가 남으므로 v가 0일 수 있는 경우 나눗셈의 안전성을 보장할 수 없습니다. 서로 다른 행에서 얻은 v와 k를 임의로 짝지어 안전 판정을 내리지 않습니다.

</details>

<details>
<summary>계층 쿼리와 재귀 CTE</summary>

[Oracle 계층 쿼리](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Hierarchical-Queries.html)는 시작 행과 하위 행을 따로 판단합니다.

단일 테이블에서 열·상수·바인딩과 행별 산술식의 타입이 확인되고 `CONNECT BY LEVEL <= 1`처럼 두 번째 깊이로 진행할 수 없으면 시작 조건인 `START WITH`를 대상의 `WHERE`로 옮길 수 있습니다.

이 경우 [계층 의사 열](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Hierarchical-Query-Pseudocolumns.html) `LEVEL`과 `CONNECT_BY_ISLEAF`를 `CAST(LEVEL AS DECIMAL(3,0))`처럼 직접 숫자로 변환한 결과는 `1`입니다.

명시한 타입과 주석을 유지하고 의사 열 토큰만 변경합니다. `START WITH`가 없으면 기존 `WHERE`는 그 자리에 유지합니다. 두 조건이 함께 있으면 임의로 합치지 않습니다. 일반 `ORDER BY`는 정렬 키·방향·NULL 순서를 별도로 대조합니다. 이때 하위 행 조건의 활성 토큰만 제거하고 주석과 줄바꿈은 유지합니다.

부모 참조 방향, 순환 표시, 경로·말단 값 또는 형제 정렬의 동등성을 확인할 수 없으면 원문을 보존하고 관련 계약을 표시합니다.

재귀 CTE에서 `n <> 7`을 조건으로 1부터 2씩 증가하면 1, 3, 5, 7을 반환합니다. 같은 보폭으로 6을 종료값으로 지정하면 도달하지 못하므로 반복 종료를 확정하지 않습니다.

PostgreSQL 프로필에서 `FETCH`는 8.4, `concat`과 `concat_ws`는 9.1, `jsonb` 경로 연산은 9.4, `GROUPING SETS`와 `GROUPING`은 9.5부터 허용합니다. `||`와 일반 `GROUP BY`는 별도로 판정합니다.

재귀 CTE에서 다음 행의 모든 열은 같은 이전 행을 기준으로 계산합니다. 복사할 열이나 종료 조건의 열을 `CAST`로 감싸면 이전 행의 열 이름과 숫자 범위·정밀도가 그대로인지 확인합니다. 예를 들어 `(a, b)`를 `(a + b, b + a)`로 갱신하면 `(2, 0)` 다음은 `(2, 2)`, `(4, 4)`입니다.

종료 조건이 참조하는 열과 그 값에 영향을 주는 열을 함께 추적합니다. 종료를 입증할 수 없거나 중간 계산이 허용 범위를 넘으면 원문을 유지합니다. 예를 들어 `n < k`에서 (1,7)로 시작해 n은 1씩 증가하고 k는 1씩 감소하면 (4,4)까지 네 행입니다.

두 열의 차이가 일정하게 변해도 개별 열의 유일성은 따로 확인합니다. 예를 들어 이전 행에서 `n + k`와 `k + 1`을 계산하고 (1,0)에서 시작하면 `n < 4`는 (1,0), (1,1), (2,2), (4,3)까지 네 행을 반환합니다. 처음 두 행의 n이 같아도 k가 변하므로 반복을 계속합니다.

단, [Oracle 19c의 재귀 WITH](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html)에서 `CYCLE`을 생략하고 `WHERE`가 n만 참조하면 n의 반복으로 순환 오류가 발생합니다.

이 경우 `RECURSION_WHERE_CYCLE` 진단으로 원문을 보호합니다. 종료 조건과 그 계산에 필요한 열이 모두 같은 상태로 돌아오면 순환으로 판정합니다. 정수 상태의 복합 조건(`AND`, `OR`, `NOT`, `BETWEEN`, `IN`)은 각 행에서 평가합니다.

상태가 반복되거나 한도 내에 종료를 확인할 수 없으면 변환하지 않습니다. 다른 열은 같은 위치의 값을 유지하거나 타입이 같은 다른 열의 이전 값을 복사할 수 있습니다. 모든 열은 같은 이전 행을 읽으므로 열을 교환하거나 복사와 누적 계산을 함께 해도 계산 순서가 바뀌지 않습니다.

누적식은 이전 행에서 일정한 폭으로 변하는 열을 더하거나 뺄 수 있습니다. 예를 들어 `total + n`에서 `n`의 부호가 바뀌면 중간 행의 최댓값과 최솟값도 확인합니다.

대상이 MySQL 또는 MariaDB라면 실제 세션의 `cte_max_recursion_depth` 또는 `max_recursive_iterations`를 확인해 CLI 옵션, YAML 또는 Java의 `MigrationRequest.Builder.recursionLimits(source, target)`으로 전달하세요.

[PostgreSQL 재귀 CTE](https://www.postgresql.org/docs/16/queries-with.html) · [MySQL WITH](https://dev.mysql.com/doc/refman/8.0/en/with.html) · [MariaDB 재귀 CTE](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/common-table-expressions/recursive-common-table-expressions-overview)

</details>

<details>
<summary>집합 연산과 중복 행</summary>

집합 연산은 결과 컬럼 타입과 중복 처리, 순서를 대조합니다. 정수나 고정 소수점으로만 구성된 결과의 모든 열을 정렬하면 동점 행은 반환값이 같습니다. 이때 페이지 경계에서 값이 같아도 `WITH TIES`가 포함하는 중복 건수는 보존해야 합니다.

각 조회의 기본 키가 같아도 `UNION ALL` 뒤에는 같은 값이 여러 번 나올 수 있습니다. 각 조회에 서로 다른 번호를 부여했다면 페이징 시 `ORDER BY branch, id`처럼 조회 번호와 키를 함께 지정하세요. 복합 키는 모든 구성 컬럼을 포함하고 조인으로 행이 늘어나지 않는지 확인하세요.

`UNION ALL`의 문자열은 길이 단위와 공백, 타입이 명시된 NULL을 확인합니다. 날짜의 합집합·교집합·차집합은 각 연산에서 가능한 날짜 범위를 따로 계산합니다.

`WHERE`의 등식·범위·`IN` 조건으로 확인한 값은 해당 관계에서 조건을 통과한 행에만 적용합니다. 예를 들어 정수 단위의 `DECIMAL(2,0)` 컬럼에 `n BETWEEN -2 AND 2 AND n <> 0`이 적용되면 다음 조회에서 가능한 제수는 −2, −1, 1, 2입니다.

평균은 이 목록에 없는 0이 될 수 있어 별도로 계산합니다. `DIVISOR_NONZERO_REQUIRED`가 표시되면 분기별로 0이 반환되는지 확인하세요.


MySQL의 `EXCEPT`·`INTERSECT`에는 이를 지원하는 서버 버전 증거가 필요합니다. 그룹 집계의 `HAVING`과 행 필터 `WHERE`는 각각의 입력 범위에서 평가하며, 윈도의 정렬 순서를 최종 출력 정렬과 따로 검증합니다.

[MySQL 집합 연산](https://dev.mysql.com/doc/refman/8.0/en/set-operations.html) · [PostgreSQL 윈도 함수](https://www.postgresql.org/docs/16/functions-window.html)

혼합 집합 연산의 우선순위를 확인할 수 없으면 `SET_OPERATOR_PRECEDENCE_REQUIRED`에 표시한 연산자 사이에서 먼저 계산할 부분을 괄호로 구분하세요. 집합 연산에서 원본 DB가 허용한 명시적 `DISTINCT`는 대상 문법이 허용하면 그대로 둡니다.

대상에서 생략해야 하는 경우 해당 토큰만 제거하고 중복 제거 의미를 검증합니다. `SET_OPERATOR` 진단의 `SET[1]`은 해당 쿼리 블록의 첫 번째 집합 연산자를 뜻합니다.

`UNION ALL`의 여러 분기를 구분하는 데 열 두 개가 함께 필요하면 정렬에도 두 열과 분기 내부의 키가 모두 필요한지 확인합니다. 예를 들어 분기 값이 `(0,0)`, `(1,1)`, `(0,1)`이면 한 열만으로 세 분기를 구별할 수 없습니다.

소계와 상세 행의 값이 모두 NULL이면 값만으로는 두 행을 구분할 수 없습니다. 각 그룹을 구분하는 키와 `GROUPING` 비트를 함께 반환하면 그룹 집합별로 중복 여부를 확인할 수 있습니다. 같은 그룹 집합을 반복하면 해당 비트도 같으므로 이 근거만으로 중복을 제거하지 않습니다.

`INTERSECT ALL`과 `EXCEPT ALL` 또는 `MINUS ALL`은 대상 서버가 지원하면 행별 중복 개수를 유지합니다. 지원되지 않는 대상에서는 교집합 양쪽 중 하나에 중복이 없거나 차집합 왼쪽에 중복이 없다는 근거가 있어야 `ALL`을 생략할 수 있습니다.

[PostgreSQL SELECT](https://www.postgresql.org/docs/16/sql-select.html) · [MariaDB INTERSECT](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/set-operations/intersect) · [Oracle 21c 집합 연산](https://docs.oracle.com/en/database/oracle/oracle-database/21/sqlrf/The-UNION-ALL-INTERSECT-MINUS-Operators.html) · [SQL Server EXCEPT와 INTERSECT](https://learn.microsoft.com/en-us/sql/t-sql/language-elements/set-operators-except-and-intersect-transact-sql)

</details>

<details>
<summary>순위·윈도 함수와 반환값</summary>

순위 함수 `RANK`·`DENSE_RANK`·`ROW_NUMBER`에 고정소수점 `CAST`가 있으면 소수 자릿수를 제외한 정수부에 최대 순위가 들어가는지 확인합니다. 두 DB의 기본 반환 범위가 다를 수 있으면 파티션 행 수 상한이 필요합니다. `ROW_NUMBER`는 동점 행의 순서까지 확정할 수 있어야 합니다.

`COUNT(*)`는 행을 세고 `COUNT(열)`은 그 열이 NULL이 아닌 행만 셉니다. 일반 집계와 윈도 집계에서 문자열·바이너리 입력을 숫자로 변환하지 않습니다. 빈 문자열과 NULL의 구분이 달라지거나 `COUNT(DISTINCT 열)`의 중복 판정 근거가 부족하면 원문을 유지합니다.

윈도 정렬에서 대상 DB의 기본 NULL 위치가 다르면 직접 참조하는 열에 한해 `ORDER BY CASE WHEN t.n IS NULL THEN 1 ELSE 0 END, t.n`처럼 위치를 보정합니다. 두 항목이 같은 열을 가리키는지 확인하고, 순위와 프레임의 동점 판정은 원래 정렬 키로 대조합니다.

윈도 숫자 집계는 명시한 고정소수점 반환 타입과 중간 계산 범위를 확인합니다. 집계 입력과 필터, 윈도 함수의 입력과 기본값은 서로 다른 파라미터 역할로 검증합니다. `MIN(n) OVER ()`는 전체 입력에서, `MIN(n) OVER (PARTITION BY p)`는 각 p 그룹에서 최솟값을 구합니다.

두 경우 모두 원래 행을 유지하며 정렬을 추가하지 않습니다. 예를 들어 `ROWS BETWEEN 2 PRECEDING AND CURRENT ROW`는 최대 세 행을 집계합니다. `RANGE BETWEEN 2 PRECEDING AND CURRENT ROW`는 정렬값 차이가 2 이내인 앞쪽 행과 동점 행을 함께 포함합니다.

예를 들어 오름차순 값이 `1, 1, 3, 8`이면 3에서 합계는 5이고 8에서는 8입니다. 숫자 오프셋은 단일 NOT NULL 고정소수점 키를 사용합니다. 시작·끝 오프셋 중 큰 절댓값과 키의 소수 자릿수, 덧셈의 올림 한 자리까지 양쪽 DB에서 표현할 수 있는지 확인합니다.

이 조건을 PostgreSQL 14 이상, MySQL 8 이상, MariaDB 10.2 이상, Oracle 19 이상 프로필에서 검증합니다. `RANGE CURRENT ROW`는 같은 정렬값을 가진 행을 모두 포함하므로 합계 범위를 확인하려면 별도의 행 수 근거가 필요합니다.

`LAG`·`LEAD`는 같은 파티션에서 같은 오프셋의 행을 선택하고 범위를 벗어날 때 같은 기본값을 반환해야 합니다. `FIRST_VALUE`·`LAST_VALUE`는 `ROWS`·`RANGE`의 시작·끝과 NULL 처리를 대조합니다. 양쪽 스키마에서 파티션 및 정렬 키의 조합이 유일함을 확인하세요.

문자열은 입력과 기본값의 타입·길이 단위가 같아야 하며, 결과의 `CAST`가 입력보다 좁으면 검토가 필요합니다. 고정소수점 반환 계약은 원본에 명시한 `CAST`로 확인할 수 있습니다.

MariaDB로 옮길 때 `LAG`·`LEAD`의 세 번째 인자가 `NULL` 리터럴이면 구분 쉼표와 리터럴만 생략하고 주석과 공백을 유지합니다. 다른 기본값은 기존 행의 NULL과 범위를 벗어난 행을 구분해야 하므로 원문을 유지합니다.

Tibero의 NULL 허용 윈도 정렬 키에는 `NULLS FIRST` 또는 `NULLS LAST` 근거를 사용합니다.

[Oracle 분석 함수](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Analytic-Functions.html) · [MariaDB LEAD](https://mariadb.com/docs/server/reference/sql-functions/special-functions/window-functions/lead) · [Tibero SQL 참조 안내서](https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=147)

`RESULT_CONTRACT_CHANGED`의 세부 사유가 `SCALAR_CARDINALITY`인 경우에는 스칼라 하위 조회의 상관 조건·키·중복을 확인하세요. `EMPTY`는 0행, `ONE`은 1행, `OPTIONAL`은 0~1행, `MULTIPLE`은 다중 행, `UNRESOLVED`는 행 수 미확정을 뜻합니다.

임의로 첫 행만 선택하면 원래 오류 조건이 사라질 수 있습니다.

</details>

<details>
<summary>조건식과 문자열 집계</summary>

`WHERE`는 참인 행만 통과시킵니다. `CASE WHEN`에서 조건이 거짓이거나 SQL UNKNOWN이면 다음 분기로 넘어갑니다. 예를 들어 `WHERE n IS NULL`에서 `COALESCE(n, 7)`은 7이지만 `WHERE n IS NULL OR id = 1`이면 `n`이 반환될 수도 있습니다.

도달하지 않는 분기도 원문과 바인딩 검증에 포함합니다.

`WHERE n IS NULL`이면 `COUNT(n)`은 0이고 `COUNT(*)`는 조건을 통과한 행을 셉니다. 한 집계의 `FILTER` 조건은 다른 집계에 적용하지 않습니다. `OVER`가 있으면 윈도 프레임 안에서 조건을 만족하는 행만 해당 집계에 반영합니다. 조건을 만족하지 않는 행도 결과와 프레임 위치에 남습니다.

윈도 집계는 프레임에 현재 행이 포함되는지 확인합니다. `LAG`와 `LEAD`의 기본값은 범위 밖의 행에만 적용하며, 실제 행의 NULL을 대신하지 않습니다.

`GROUP BY`가 없는 전체 집계는 입력이 없어도 결과 행을 반환할 수 있어 `IS NOT NULL` 조건만으로 `MAX`나 문자열 집계의 비NULL 반환을 보장하지 않습니다.

문자열 집계는 그룹당 최대 입력 행 수와 구분자 길이로 결과의 문자 수와 바이트 수를 각각 계산합니다. 입력이 두 행이고 값마다 최대 5자·20바이트이면 구분자 `'한'`을 포함한 결과는 UTF-8 기준 최대 11자·43바이트입니다.

구분자를 `SEPARATOR` 절로 이동할 때는 원래 리터럴 표기를 보존하며, 주석이 함께 이동해야 하면 검토 대상으로 남깁니다. `string_agg`와 `LISTAGG` 사이에서 `VARCHAR` 구분자를 바인딩하면 `?`를 유지하고 실제 후보의 최대 문자 수와 최대 바이트 수를 각각 검사합니다.

NULL, Oracle의 빈 문자열 또는 확인되지 않은 후보가 있으면 원문을 유지합니다. `GROUP_CONCAT`의 `SEPARATOR`로 바인딩을 이동하거나 실제 값을 SQL에 삽입하지 않습니다.

Oracle 19c의 `LISTAGG(DISTINCT …)`를 SQL Server의 `STRING_AGG`로 옮길 때는 중복 제거 전의 입력을 확인합니다. 예를 들어 그룹 키와 조회 조건이 복합 유일 키 전체를 지정해 그룹당 최대 한 행이라는 사실을 양쪽에서 확인하면 `DISTINCT`만 생략할 수 있습니다.

대상의 키 근거가 부족하면 원문을 유지합니다. 예를 들어 두 행 사이의 구분자 ‘한’은 한 글자이며 UTF-8로 3바이트입니다. 작은따옴표 두 개로 표기한 구분자는 실제 값 한 글자로 계산하고 원문 표기는 유지합니다.

외부 형변환 전 [Oracle LISTAGG](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/LISTAGG.html)는 표준 설정의 4,000바이트, [SQL Server STRING_AGG](https://learn.microsoft.com/en-us/sql/t-sql/functions/string-agg-transact-sql?view=sql-server-ver16)는 가변 길이 VARCHAR 입력의 8,000바이트 한도 안에 있는지 확인합니다.

[PostgreSQL 9.4](https://www.postgresql.org/docs/9.4/release-9-4.html)부터 사용할 수 있는 `SUM(x) FILTER (WHERE p)`는 조건과 인자 평가를 보존할 때 `SUM(CASE WHEN p THEN x END)`로 변환합니다.

`x` 내부의 타입 표기도 대상에 맞게 함께 변경할 수 있습니다. 예를 들어 PostgreSQL `CAST(1 AS NUMERIC(4,0))`은 MySQL에서 `CAST(1 AS DECIMAL(4,0))`로 이동하며 정밀도와 소수 자릿수는 유지합니다.

`AGGREGATE_FILTER_PROFILE_REQUIRED`가 나오면 원본 세부 버전을 확인하세요. `profileChecks.AGGREGATE_FILTER.to`가 `FORBIDDEN`이어도 대상에서 `CASE`를 사용한 후보는 별도로 검증합니다.

</details>

<details>
<summary>SUM·AVG와 정밀도</summary>

부호 있는 정수의 `SUM`과 `AVG`는 바깥 `CAST`를 적용하기 전 누적 범위부터 확인합니다.

[PostgreSQL](https://www.postgresql.org/docs/16/functions-aggregate.html)에서 `SUM(INT)`는 `bigint`로 누적하지만 [SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/functions/sum-transact-sql?view=sql-server-ver16)에서는 `int` 한도를 확인해야 합니다.

`1073741824` 두 행의 합은 이 한도를 넘으므로 결과를 `DECIMAL(20,0)`으로 감싸도 자동 변환하지 않습니다.

[정수 평균](https://learn.microsoft.com/en-us/sql/t-sql/functions/avg-transact-sql?view=sql-server-ver16)은 가능한 비NULL 행 수마다 나머지 없이 나누어지고 누적 합이 허용 범위 안에 있어야 합니다. 윈도 집계는 프레임의 행 수 상한을 적용합니다.

`PARTITION BY`에서 명시적 이진 정렬을 적용한 문자열 열은 `PRINTABLE_ASCII_KEY`와 문자셋을 확인하고 해당 키의 위치를 유지합니다.

예를 들어 PostgreSQL의 `COLLATE "C"`와 MySQL·MariaDB의 `COLLATE utf8mb4_bin`을 대조할 때 `utf8mb4` 설정과 실제 길이 단위를 함께 확인합니다.

고정소수점 `SUM`과 `AVG`는 그룹에 들어갈 수 있는 행 수, `DISTINCT` 적용, 중간 결과 범위와 명시 반환 정밀도를 대조합니다. 소계 집계는 `ROLLUP`, `CUBE`, `GROUPING SETS`가 만드는 각 그룹을 분석합니다.

`GROUP BY region, GROUPING SETS ((city), (), ())`에서는 지역별 소계 두 건을 모두 유지합니다.

[PostgreSQL 중첩 집합](https://www.postgresql.org/docs/16/queries-table-expressions.html#QUERIES-GROUPING-SETS)을 [SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/queries/select-group-by-transact-sql)로 옮길 때 안쪽 `GROUPING SETS`의 키워드와 괄호만 제거하고 주석과 각 집합의 키를 유지합니다.

예를 들어 `GROUPING SETS ((q.a), (), ())`에 있는 두 총계 행이 유지되어야 하며, 소계가 생기는 컬럼에는 원본 선언과 관계없이 NULL이 올 수 있습니다.

`GROUPING SETS ((a,b),(a),())`는 열 순서와 총계 횟수가 일치하고 주석을 잃지 않는 경우 `a,b WITH ROLLUP`으로 변환할 수 있습니다. `CAST(GROUPING(a) AS DECIMAL(1,0))`은 집계 키에 포함된 실제 NULL에는 0을, 키가 빠진 소계에는 1을 반환합니다.

[PostgreSQL GROUPING](https://www.postgresql.org/docs/16/functions-aggregate.html) · [MySQL ROLLUP](https://dev.mysql.com/doc/refman/8.0/en/group-by-modifiers.html) · [PostgreSQL 테이블 표현식](https://www.postgresql.org/docs/16/queries-table-expressions.html) · [SQL Server GROUP BY](https://learn.microsoft.com/en-us/sql/t-sql/queries/select-group-by-transact-sql?view=sql-server-ver16)

</details>

<details>
<summary>페이징과 TOP WITH TIES</summary>

`LIMIT/OFFSET` 및 `OFFSET … FETCH`는 같은 순서에서 같은 행 범위를 선택해야 합니다. Oracle에서 정렬된 인라인 뷰를 감싼 단순 조회의 `WHERE ROWNUM < 4`는 정렬 결과가 확정되면 안쪽 조회에서 3행으로 제한합니다.

`WHERE (ROWNUM = 1 OR ROWNUM <= 3) AND ROWNUM < 8`도 같은 결과입니다. 각 조건이 첫 행부터 이어져야 하며, 첫 행이 제외되는 조건을 `OFFSET`으로 바꾸지 않습니다.

같은 조회의 정렬 전에 적용되는 [ROWNUM](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/ROWNUM-Pseudocolumn.html)은 이 규칙에서 제외합니다.

정수 키에 `IN (1, CAST(1.50 AS DECIMAL(9,2)))`을 적용하면 양쪽 DB에서 손실 없는 비교가 입증될 때 정수 `1`만 후보로 남습니다. 복합 키 일부가 WHERE의 필수 동등 조건으로 고정되면 나머지 열을 기준으로 정렬의 유일성을 판단합니다.

실제 값이 모두 알려진 경우에는 페이징 경계가 같은 정렬 키를 가진 서로 다른 행을 가르는지도 확인합니다. 페이징 매개변수에는 NULL이 아닌 정수 범위가 필요합니다. 시작 위치는 0 이상, 건수는 1 이상이어야 합니다.

예를 들어 `LIMIT ?`를 `OFFSET 0 ROWS FETCH NEXT ? ROWS ONLY`로 바꿀 때 바인딩을 그대로 둡니다. 두 매개변수의 순서를 뒤집어야 하면 원문을 보존합니다.

[Oracle 행 범위 제한](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html) · [SQL Server OFFSET 및 FETCH](https://learn.microsoft.com/en-us/sql/t-sql/queries/select-order-by-clause-transact-sql?view=sql-server-ver16)

SQL Server의 `TOP (n) WITH TIES`를 변환할 때는 경계와 정렬 키가 같은 행도 반환해야 합니다. PostgreSQL, Oracle, MariaDB에서 대상 버전이 해당 문법을 지원하면 `FETCH … WITH TIES`로 표현합니다.

일반 `TOP (n)`은 유일한 정렬이 확인되면 대상 방언의 행 범위 구문을 사용합니다. `TOP (?)`처럼 인자를 다른 절로 옮겨야 하면 원문을 보존합니다. MySQL·MariaDB의 `LIMIT ?, ?`는 PostgreSQL에서 `OFFSET ? ROWS FETCH NEXT ? ROWS ONLY`로 표현할 수 있습니다.

시작 위치와 건수에 각각 연결된 주석, 개행, 바인딩 순서는 그대로 유지합니다. 복합 고유 키에 NULL 허용 열이 있으면 모든 해당 열에서 NULL을 배제하는 필수 조건을 확인합니다. 파생 조회의 `DISTINCT`와 `GROUP BY`가 보장하는 결과 행의 유일성은 테이블의 쓰기 제약과 구분합니다.

입력 행을 확정할 수 있으면 시작 위치와 건수의 후보별로 서로 다른 동점 행이 페이지 경계에서 나뉘는지 확인합니다. 예를 들어 2번째와 3번째 행이 동점이면 첫 페이지 건수가 1 또는 3일 때와 2도 가능할 때의 판정이 달라집니다. 모든 건수 후보가 동점 그룹 사이에서 끝나는 경우에는 일반 행 제한으로도 같은 결과를 반환합니다.

출력 값이 같은 중복 행도 각각 한 건으로 계산합니다. 정적 분석으로 입력 행 전체를 확정할 수 있으면 가변 페이지의 원본과 대상에서 행 제한 전 중복 개수와 정렬 키를 함께 대조합니다. 시작 위치가 바뀌어도 같은 행의 복사본 안에서만 이동하고 반환 건수가 고정되면 동일한 결과로 판정합니다.

동점 행이 추가될 수 있고 대상에 동등한 구문이 없으면 원문을 검토 대상으로 유지합니다.

[SQL Server TOP](https://learn.microsoft.com/en-us/sql/t-sql/queries/top-transact-sql?view=sql-server-ver16) · [PostgreSQL SELECT](https://www.postgresql.org/docs/16/sql-select.html) · [MariaDB OFFSET/FETCH](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/select-offset-fetch)

`IN`·`NOT IN` 하위 쿼리에 행 제한이 있으면 [MySQL](https://dev.mysql.com/doc/refman/8.0/en/subquery-restrictions.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/subquery-limitations)로 옮길 때 외부 행 참조를 확인합니다.

독립된 쿼리는 `IN (SELECT * FROM (SELECT … ORDER BY … LIMIT 5) AS jsm_page)`처럼 정렬과 행 제한을 안쪽에 유지합니다. 상관 관계를 유지할 수 없으면 `IN_SUBQUERY_LIMIT_UNAVAILABLE`로 원문을 보호합니다.

</details>

<details>
<summary>조인·파생 테이블·LATERAL·APPLY</summary>

파생 테이블 `AS d(k)`가 두 열을 반환하고 두 번째 열 이름이 `y`라면 [PostgreSQL](https://www.postgresql.org/docs/16/queries-table-expressions.html)의 생략 규칙에 따라 `y`를 상속합니다.

[SQL Server](https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16)로 옮기면 `AS d(k, [y])`처럼 상속된 열만 보완합니다.

[MySQL 8.0](https://dev.mysql.com/doc/refman/8.0/en/derived-tables.html)과 [MariaDB 11.7 이상](https://mariadb.com/docs/server/reference/sql-statements/data-manipulation/selecting-data/subqueries/subqueries-in-a-from-clause-derived-tables)에서도 대상의 인용 규칙을 따릅니다.

이름이 중복되거나 지원 버전과 출력 열을 확인하기 어려우면 원문을 유지합니다.

`USING`과 `NATURAL`을 SQL Server로 옮길 때는 공통 키의 등가 조건을 `ON`에 나타냅니다. 변경 구간의 `sourceContract`와 `targetContract`는 각각 원본과 대상의 비교 키 개수 및 타입을 보여 줍니다.

상관 `WHERE`를 `ON`으로 옮기는 경우에는 삭제 구간과 삽입 구간에서 각각 확인하세요. 모든 키를 검사하고 표시할 때는 처음 8개 뒤에 나머지 개수를 붙입니다. `FROM a, b LEFT JOIN c USING (id)`의 `id`는 `b`와 `c`에서 찾습니다.

`SELECT *`에서는 `a`의 열이 먼저 나오고 이어서 `b`와 `c`의 병합 결과가 나옵니다. `FROM a, b RIGHT JOIN c ON …`에서 일치하지 않은 `c`의 행은 `b`의 열만 NULL로 채운 뒤 `a`의 각 행과 결합합니다. `a`가 비면 결과도 비게 됩니다.

공통 열은 `LEFT JOIN`에서 왼쪽 값, `RIGHT JOIN`에서 오른쪽 값, `FULL JOIN`에서 양쪽 중 NULL이 아닌 값을 유지합니다.

PostgreSQL에서 `a FULL JOIN b USING (id) FULL JOIN c USING (id)`의 두 번째 조인은 `a.id`와 `b.id`를 병합한 값으로 `c.id`를 비교합니다. 같은 수치 타입의 병합 입력이 8개 이하면 결과 열에서도 이 순서를 유지합니다.

관계별 컬럼 정의와 원본의 병합 열 순서를 확인할 수 있으면 별표를 대상의 명시 컬럼 목록으로 표현합니다.

[PostgreSQL 표 표현식](https://www.postgresql.org/docs/16/queries-table-expressions.html) · [MySQL JOIN](https://dev.mysql.com/doc/refman/8.0/en/join.html) · [SQL Server JOIN](https://learn.microsoft.com/en-us/sql/t-sql/queries/from-transact-sql?view=sql-server-ver16)

[Oracle 외부 조인 표시](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Joins.html)를 사용하는 두 테이블 조회는 선택 테이블의 열과 필터 위치를 확인합니다.

`FROM parent p, child c WHERE p.id=c.pid(+) AND c.kind(+)=1 AND p.id>0`에서 처음 두 조건은 `LEFT JOIN`의 `ON`으로, `p.id>0`은 `WHERE`로 유지됩니다. 괄호로 묶인 조인 조건도 같은 방식으로 처리합니다.

일치하는 행이 없는 대상을 찾는 `c.pid IS NULL`과 `BETWEEN`, `IN`은 조인 뒤의 `WHERE`에 유지합니다. `c.kind=1`처럼 표시가 없는 후속 필터를 `ON`에 넣으면 결과가 달라질 수 있습니다. 열 소유자 충돌, 일부만 표시된 복합 키, 표시 내부의 주석은 원문에서 확인하세요.

`LATERAL`과 `APPLY`는 오른쪽 파생 테이블이 참조할 수 있는 왼쪽 행과 외부 조인의 NULL 확장을 대조합니다.

PostgreSQL의 `FROM a, LATERAL (...) b`에서 `a`가 단일 테이블이나 `p JOIN q ON p.id=q.id`처럼 하나로 묶인 조인이고 `b`가 마지막 항목이면 쉼표 주변의 주석과 개행을 보존하며 대상에 맞게 `CROSS APPLY` 또는 `CROSS JOIN LATERAL`로 옮깁니다.

MySQL에서 `LATERAL`을 사용하려면 8.0.14 이상임을 확인하세요. `JOIN LATERAL`의 조건이 항상 참이면 `CROSS APPLY`로 바꿀 수 있습니다. 일반 조인으로 옮길 때는 상관 조건에서 사용하는 내부 키가 모두 파생 테이블의 출력에 있어야 합니다.

단순 숫자 열의 `=`, `<>`, `<`, `<=`, `>`, `>=` 비교가 `AND`로 연결되면 각 비교의 열과 순서를 유지해 `ON`으로 옮기고 다시 대조합니다. 예를 들어 `c.n <= p.n AND p.n < c.k`에서 두 경계의 포함 여부를 각각 확인합니다.

`OR` 분기나 이동이 필요한 주석이 있으면 원문을 유지합니다.

[PostgreSQL LATERAL](https://www.postgresql.org/docs/16/queries-table-expressions.html#QUERIES-LATERAL) · [Oracle APPLY와 LATERAL](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/SELECT.html) · [MySQL LATERAL](https://dev.mysql.com/doc/refman/8.0/en/lateral-derived-tables.html)

스냅샷의 `incomplete`에 외래 키 수집 실패가 기록되어 있으면 빈 `foreignKeys` 배열만으로 참조가 없다고 판단하지 않습니다. 일반 INSERT는 해당 테이블이 참조하는 키, DELETE는 해당 테이블을 참조하는 키, UPDATE와 DROP TABLE은 양쪽 키의 수집 상태를 확인합니다.

MERGE는 동작별로 검사합니다. UPSERT는 삽입할 행과 충돌 시 갱신할 행의 외래 키를 각각 검사합니다. `excluded.m`이나 `VALUES(m)`은 해당 입력 행의 `m` 값을 사용합니다. 삽입 값이 NULL이어도 갱신 분기에서 다른 값을 쓰면 같은 근거를 사용할 수 없습니다.

함수나 프로시저의 선언·시그니처 수집에 실패하면 관련 호출의 매핑을 보류합니다. 독립적인 조회는 계속 분석합니다.

</details>

#### 테이블과 키

<details>
<summary>테이블 선언과 인덱스</summary>

고정소수점 테이블 선언은 컬럼 순서, 정밀도, NULL과 기본키를 함께 대조합니다. 예를 들어 MySQL의 `DECIMAL(4,0)`을 PostgreSQL로 옮길 때는 `NaN`을 제외하는 상한 제약으로 기존 값의 범위를 유지합니다. PostgreSQL 선언을 다른 DB로 옮길 때도 유한 값만 허용한다는 근거를 확인합니다.

스키마 파일에서 확인된 제약은 해당 컬럼을 읽는 SQL의 검증에 사용합니다. [PostgreSQL 숫자 타입](https://www.postgresql.org/docs/16/datatype-numeric.html)

로컬 스키마에 이미 설치된 인덱스를 기술할 때는 테이블을 먼저 선언하세요. 필터가 있는 고유 인덱스는 전체 행의 고유성을 보장하지 않습니다. PostgreSQL에서는 상속 대상 행의 범위까지 확인해야 조회 결과의 고유성을 인정합니다. 로컬 선언만으로 새 인덱스를 생성할 이름이 비어 있다고 판단하지 않습니다.

일반 정렬 인덱스는 복합 키 순서와 정렬 방향, 테이블·인덱스의 스키마를 함께 검증합니다.

스냅샷의 `indexContracts` 배열에 `TABLE_CAT`, `TABLE_SCHEM`, `TABLE_NAME`을 원래 스냅샷과 같은 값으로 지정하고, 오프라인 B-tree 생성과 이름 충돌이 없는지 확인한 뒤 `"evaluation": "OFFLINE_BTREE"`, `"availableNames": ["sales_ix"]`를 등록합니다.

대상 DB에서 내림차순의 동작이 해당 버전에 따라 달라지면 버전을 확인하세요.

[PostgreSQL CREATE INDEX](https://www.postgresql.org/docs/16/sql-createindex.html) · [SQL Server CREATE INDEX](https://learn.microsoft.com/en-us/sql/t-sql/statements/create-index-transact-sql?view=sql-server-ver16) · [Oracle CREATE INDEX](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/CREATE-INDEX.html) · [MariaDB 인덱스 방향](https://mariadb.com/docs/release-notes/community-server/10.11/what-is-mariadb-1011)

고유 인덱스는 해당 키 순서와 기존 데이터의 유일성을 확인한 경우에만 `uniqueKeys`를 추가합니다. PostgreSQL 16과 SQL Server 2022 사이의 `WHERE m IS NOT NULL` 필터는 `notNullFilters`에 키 컬럼을 지정합니다.

SQL Server에서는 생성과 이후 쓰기에 필요한 [SET 옵션](https://learn.microsoft.com/en-us/sql/t-sql/statements/create-index-transact-sql?view=sql-server-ver16#required-set-options-for-filtered-indexes)을 먼저 확인하세요.

예를 들어 다음은 `app.t`에서 `m`이 NULL인 행을 제외하고 `(m, n)` 순서의 유일성을 확인한 경우에 사용하는 스냅샷 항목입니다. 나머지 키는 NULL을 허용하지 않아야 합니다. 양쪽 스냅샷에는 각 DB의 물리 이름을 사용합니다.

```json
{
  "TABLE_SCHEM": "app",
  "TABLE_NAME": "t",
  "evaluation": "OFFLINE_BTREE",
  "availableNames": ["sales_ix"],
  "uniqueKeys": {"sales_ix": ["m", "n"]},
  "notNullFilters": {"sales_ix": "m"}
}
```

</details>

<details>
<summary>고유 키와 NULL 중복 판정</summary>

JDBC 스냅샷은 고유 인덱스를 `uniqueIndexes`에, 참조 대상과 변경 규칙을 `foreignKeys`에 기록합니다. `SCHEMA_REFERENCE_OWNER_REQUIRED`가 표시되면 `FKTABLE_SCHEM`과 `PKTABLE_SCHEM`을 테이블 소유자와 대조하세요.

같은 테이블에서 이름이 있는 외래 키는 `FK_NAME`별로 구분합니다. 복합 키는 `KEY_SEQ`를 1부터 연속으로 지정하고 참조 대상과 갱신·삭제 규칙을 일치시키세요. 이름 없는 키의 구성 열은 함께 검토합니다.

실제 제약의 [NULL 처리 방식](https://www.postgresql.org/docs/16/sql-createtable.html)이 확인된 경우 이름 있는 외래 키의 모든 행에 `"nullMatch":"SIMPLE"` 또는 `"nullMatch":"FULL"`을 동일하게 추가할 수 있습니다.

이 필드는 스냅샷 확장 항목입니다. `SIMPLE`이면 각 대입 행에서 해당 키의 한 열 이상이 SQL NULL임을 확인합니다. 생략하거나 `FULL`이면 모든 구성 열의 SQL NULL을 확인합니다. 원본과 대상의 근거는 별도로 지정하세요.

[JDBC 인덱스 정보](https://docs.oracle.com/javase/8/docs/api/java/sql/DatabaseMetaData.html#getIndexInfo-java.lang.String-java.lang.String-java.lang.String-boolean-boolean-)의 필터는 존재 여부만 저장합니다.

즉시 유일하며 필터가 없고 모든 키 컬럼이 NOT NULL인 인덱스는 `keyContracts`에 `{"TABLE_NAME":"t","INDEX_NAME":"uq_m","columns":["m"],"evaluation":"STATEMENT_UNIQUE"}`처럼 등록합니다.

카탈로그와 스키마가 있으면 함께 지정하고 복합 키는 인덱스 순서대로 모두 입력하세요. `uniqueIndexes`에서 같은 인덱스의 모든 행은 `TYPE`과 `INDEX_QUALIFIER`가 일치해야 합니다. 인덱스 카탈로그가 없는 경우에는 모든 행에서 `INDEX_QUALIFIER`를 생략할 수 있습니다.

NULL 허용 열을 포함한 고유 키는 해당 열의 `uniqueIndexes` 행에 실제 중복 판정 방식인 `NULL_POLICY`를 명시하세요. NULL이 없는 행에서만 유일성이 확인되는 키를 전체 행의 정렬 근거로 사용하지 않습니다.

| 중복 판정 | NULL이 들어 있는 키의 동작 | 기본 설정 근거 |
| --- | --- | --- |
| `DISTINCT` | NULL이 하나라도 있는 키는 중복을 허용 | [PostgreSQL](https://www.postgresql.org/docs/16/ddl-constraints.html), [MySQL](https://dev.mysql.com/doc/refman/8.0/en/create-index.html), [MariaDB](https://mariadb.com/docs/server/reference/data-types/null-values), Oracle 단일 열 |
| `NOT_DISTINCT` | 같은 위치의 NULL을 포함한 동일 조합을 거부 | [SQL Server](https://learn.microsoft.com/en-us/sql/relational-databases/indexes/create-unique-indexes?view=sql-server-ver16) |
| `ALL_NULL_EXEMPT` | 모든 열이 NULL인 키는 허용하고, 일부만 NULL인 동일 조합은 거부 | [Oracle 복합 키](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/constraint.html) |

기본 설정과 다른 정책을 임의로 기본값으로 등록하지 마세요. Tibero의 NULL 허용 고유 키는 별도 근거가 필요합니다.

삽입·갱신 대상 테이블의 기본 키와 고유 인덱스가 `keyContracts`에서 누락되면 `SCHEMA_WRITE_KEY_CONTRACT_REQUIRED`가 표시됩니다. 테이블과 키 중 한쪽의 `TABLE_SCHEM`이 빠지면 같은 이름의 테이블 중 카탈로그가 일치하거나 미확정인 대상이 보호됩니다.

양쪽 DB의 소유자·카탈로그·키 이름과 전체 열 순서를 대조하고 문장 실행 시점의 유일성이 확인된 키만 등록하세요. 일반 인덱스와 테이블 통계는 고유 키로 등록하지 않습니다.

</details>

<details>
<summary>기본키·외래 키·기본값·COMMENT</summary>

JDBC 스냅샷의 `primaryKeys`에는 드라이버가 조회한 기본키의 이름과 컬럼 순서가 있습니다.

기본키를 페이징의 유일 정렬 근거로 사용하려면 해당 키가 실제 조회 범위에서 즉시 유일함을 확인하고, `keyContracts` 배열에 같은 `TABLE_CAT`, `TABLE_SCHEM`, `TABLE_NAME`, `PK_NAME`과 `"evaluation": "STATEMENT_UNIQUE"`를 등록합니다.

복합 기본키에는 `"columns": ["n", "m"]`처럼 `KEY_SEQ` 순서로 모든 열을 명시하면 누락과 순서 오류를 검사합니다. `SCHEMA_ORDER_KEY_COLLECTION_INCOMPLETE`가 나오면 스냅샷의 `incomplete` 항목과 해당 테이블의 키 수집 결과를 대조하세요.

PostgreSQL의 상속 테이블처럼 기본키가 전체 조회 범위를 보장하는지 별도 확인이 필요한 경우에는 이 범위를 함께 확인하세요.

[JDBC 메타데이터](https://docs.oracle.com/javase/8/docs/api/java/sql/DatabaseMetaData.html#getPrimaryKeys-java.lang.String-java.lang.String-java.lang.String-) · [PostgreSQL 상속](https://www.postgresql.org/docs/16/ddl-inherit.html)

DML에서는 부모 키의 갱신과 부모 행의 삭제, 자식 키의 대입을 구분합니다. 자식 키를 쓰는 경우 생략한 열의 기본값을 포함해 모든 행의 모든 자식 키 열이 SQL `NULL`임을 확인하면 참조 값 검사를 통과합니다. 입력값을 모르는 경우에는 이 조건을 충족하지 않습니다.

PostgreSQL 16과 SQL Server 2022 사이에서 `ON DELETE SET DEFAULT`와 `ON UPDATE SET DEFAULT`를 대조할 때는 복합 키의 각 열에 적용할 기본값과 NULL 허용 여부를 확인합니다. NOT NULL 열에 기본값이 없거나 변경 경로가 겹치면 자동 적용하지 않습니다.

스냅샷의 `UPDATE_RULE`, `DELETE_RULE`, `DEFERRABILITY`에는 JDBC DatabaseMetaData 코드를 사용하세요. 생략한 규칙은 명시적 NO ACTION과 구분합니다.

자기 참조 외래 키는 같은 CREATE TABLE 문장의 기본 키나 유일 키와 열 순서·값 영역을 대조합니다. 자기 참조에 연쇄 삭제나 갱신이 있으면 별도 검토가 필요합니다.

숫자 상수 기본값은 대상 컬럼에 반올림 없이 저장할 수 있어야 합니다. NULL을 허용하는 숫자 열의 `DEFAULT NULL`은 기본값을 생략한 선언과 구분해 보존합니다. SQL Server가 대상이면 세션 설정과 관계없이 NULL을 허용해야 하는 컬럼에 `NULL`을 명시합니다.

SQL Server 원본의 컬럼 선언이 세션 기본값에 의존하면 `NULL` 또는 `NOT NULL` 근거를 확인하세요.

[PostgreSQL 기본값](https://www.postgresql.org/docs/16/ddl-default.html) · [SQL Server 컬럼 선언](https://learn.microsoft.com/en-us/sql/t-sql/statements/alter-table-column-definition-transact-sql?view=sql-server-ver16)

`COMMENT ON TABLE`과 `ALTER TABLE … COMMENT`는 테이블 이름과 저장 문자열을 대조합니다. 예를 들어 PostgreSQL의 `COMMENT ON TABLE bill IS '금액 -- 007';`은 MySQL에서 `ALTER TABLE bill COMMENT '금액 -- 007';`로 계획합니다.

문구 속 `--`는 문자열 일부입니다. 컬럼이나 SQL Server 확장 속성은 대상의 저장 방식에 맞는 근거가 필요합니다.

[PostgreSQL COMMENT](https://www.postgresql.org/docs/16/sql-comment.html) · [MySQL ALTER TABLE](https://dev.mysql.com/doc/refman/8.0/en/alter-table.html) · [SQL Server 확장 속성](https://learn.microsoft.com/en-us/sql/relational-databases/system-stored-procedures/sp-addextendedproperty-transact-sql?view=sql-server-ver16)

</details>

<details>
<summary>객체 삭제와 스냅샷 예제</summary>

**객체 삭제 구문의 검토**

`DROP TABLE`과 `DROP SEQUENCE`는 스키마와 객체 이름을 명시하고 다른 문장과 분리하세요. JSM은 SQL 파일의 변환 계획만 작성합니다.

실제 실행 시에는 [MySQL의 암묵적 커밋](https://dev.mysql.com/doc/refman/8.0/en/drop-table.html), [Oracle의 휴지통 동작](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/DROP-TABLE.html), [PostgreSQL의 시퀀스 의존성](https://www.postgresql.org/docs/16/sql-dropsequence.html)을 비롯한 환경별 차이를 확인하세요.

독립적인 영구 테이블이나 시퀀스이며, 다른 객체가 의존하지 않고 외부 트랜잭션·롤백·복구 동작에 기대지 않는 경우에만 양쪽 스냅샷의 `dropContracts` 배열에 해당 항목을 등록합니다. 같은 논리 객체에는 양쪽에 같은 `contractId`를 지정하세요. 다음은 배열의 예입니다.

```json
[
  {
    "TABLE_SCHEM": "app",
    "TABLE_NAME": "archive",
    "scope": "ISOLATED_PERMANENT_TABLE",
    "contractId": "archive_table",
    "execution": "STANDALONE_NO_RECOVERY"
  },
  {
    "SEQUENCE_SCHEM": "app",
    "SEQUENCE_NAME": "ids",
    "scope": "ISOLATED_SEQUENCE",
    "contractId": "archive_numbers",
    "execution": "STANDALONE_NO_RECOVERY"
  }
]
```

테이블의 경우 실제 열 순서·타입·키 및 `foreignKeys` 자료가 필요합니다. 외래 키가 없음을 확인했을 때만 빈 배열을 사용하세요. 시퀀스의 경우 `sequenceDdl`에 같은 객체가 있어야 합니다. `CASCADE`, `PURGE` 같은 추가 조건은 별도로 검토하세요.

같은 종류의 객체를 한 문장에서 삭제하는 경우 각 객체의 스키마와 고유한 `contractId`를 확인합니다. 모든 객체가 서로 독립적이며 오류나 부분 실행에 따른 차이가 업무에 영향을 주지 않는다고 확인했을 때만 각 객체의 양쪽 계약에 같은 `"independentGroup": "staging"`을 지정하세요.

PostgreSQL 16, SQL Server 2022, MariaDB 10.11의 테이블과 시퀀스, MySQL 8.0의 테이블에서 이 목록을 처리합니다. 객체 순서와 주석은 그대로 유지하며 하나라도 근거가 부족하면 문장 전체를 보존합니다. 여러 단일 문장으로 자동 분리하지 않습니다.

`DROP TABLE IF EXISTS`와 `DROP SEQUENCE IF EXISTS`는 해당 객체가 없어도 업무상 부작용이 없고 경고나 알림을 사용하지 않을 때만 양쪽 항목에 `"ifAbsent": "NO_EFFECT_NOTICE_UNOBSERVED"`를 추가합니다. 조건 없는 DROP에는 이 속성을 생략하세요.

JSM은 조건을 추가하거나 제거하지 않습니다. 양쪽 서버 버전이 구문을 지원해야 하며 [Oracle 19c](https://docs.oracle.com/en/database/oracle/oracle-database/19/lnpls/release-changes.html)는 19.28 이상의 실제 업데이트 버전이 필요합니다.

시퀀스는 별도로 할당 계약도 대조합니다.

</details>

#### 함수와 타입

<details>
<summary>고정소수점·반올림·나눗셈</summary>

고정소수점 선언에서 `DECIMAL(5)`는 소수 자릿수가 0입니다. 정밀도와 소수 자릿수의 원래 표기를 유지하며, 반올림이나 절삭이 필요한 값은 검토 대상으로 남깁니다.

정수 연산이 `DECIMAL(p,s)` 또는 이에 대응하는 명시적 타입으로 반환되면 컬럼과 바인딩의 값 범위를 각 중간 연산에 적용합니다. 함수 입력에서 발생할 수 있는 오버플로, `CASE` 분기의 공통 타입과 NULL, 최종 정밀도를 함께 대조합니다.

[PostgreSQL 수학 연산자](https://www.postgresql.org/docs/16/functions-math.html) · [SQL Server 정밀도와 scale](https://learn.microsoft.com/en-us/sql/t-sql/data-types/precision-scale-and-length-transact-sql?view=sql-server-ver16)

고정소수점의 `ROUND`, `TRUNC`, `FLOOR`, `CEIL`, 나눗셈과 나머지는 명시 반환 타입 안에서 중간 결과까지 대조합니다. SQL Server에서 `ROUND`의 세 번째 인자가 정수 리터럴이면 0은 반올림, 0 이외의 값은 절삭을 뜻합니다.

`ROUND`는 최종 CAST 전에 오버플로할 수 있고, MySQL의 `ROUND`와 `TRUNCATE`는 8.0.21부터 적용되는 반환 타입 규칙에 서버 버전 근거가 필요합니다. 제수 0이나 세션 설정에 따라 달라지는 나눗셈은 검토 항목을 확인하세요.

[SQL Server ROUND](https://learn.microsoft.com/en-us/sql/t-sql/functions/round-transact-sql?view=sql-server-ver16) · [MySQL 숫자 함수](https://dev.mysql.com/doc/refman/8.0/en/mathematical-functions.html)

정수 나눗셈은 바깥쪽 CAST보다 먼저 계산됩니다.

예를 들어 두 입력이 부호 있는 64비트 정수이고 결과도 같은 정수 타입이면 [PostgreSQL의 `/`](https://www.postgresql.org/docs/16/functions-math.html)와 [SQL Server의 `/`](https://learn.microsoft.com/en-us/sql/t-sql/language-elements/divide-transact-sql)는 [MySQL의 `DIV`](https://dev.mysql.com/doc/refman/8.0/en/arithmetic-functions.html)와 [MariaDB의 `DIV`](https://mariadb.com/docs/server/reference/sql-functions/numeric-functions/div)에 대응합니다.

`-7`을 `3`으로 나눈 몫은 `-2`입니다. 제수에 0이 포함되거나 최솟값을 -1로 나눌 수 있으면 원문을 유지합니다. 파생 테이블과 CTE의 행을 확정할 수 있으면 같은 행의 분자와 분모를 함께 분석합니다.

</details>

<details>
<summary>대상 관계와 숫자식</summary>

대상 관계를 검증할 때 `TARGET_SCHEMA_REQUIRED`가 나오면 `--schema-target`으로 DDL 또는 스냅샷을 지정합니다. `TARGET_RELATION_UNRESOLVED`와 `TARGET_COLUMN_UNRESOLVED`는 제공한 자료의 소유자·검색 순서·인용 이름·매핑을 확인하세요.

`DECODE(a, b, 0, 9) != 0`은 두 값이 다를 때 참입니다. JSM은 두 분기의 숫자를 각각 비교해 NULL을 포함한 비교의 의미를 확인합니다. 두 분기가 같은 결과를 내면 단순 동등 비교로 바꾸지 않습니다.

숫자 컬럼과 상대 값이 모두 비NULL임을 양쪽 스키마와 조인 범위에서 확인하면 Oracle·Tibero의 `DECODE` 추가를 피하거나 SQL Server 구버전에서 `=` 또는 `<>`로 직접 비교합니다. 외부 조인에서 NULL이 추가될 수 있는 열은 선언이 `NOT NULL`이어도 이 최적화에서 제외합니다.

그 밖의 숫자 조건의 NULL-safe 비교는 피연산자를 유지하면서 대상 버전에 맞는 `<=>`, `IS [NOT] DISTINCT FROM` 또는 `DECODE` 비교로 변환합니다. SQL Server에서 `IS [NOT] DISTINCT FROM`을 사용하려면 2022 이상이 필요합니다.

연산자 안의 주석·줄바꿈을 그대로 둘 수 없는 변경은 검토합니다.

[SQL Server NULL-safe 비교](https://learn.microsoft.com/en-us/sql/t-sql/queries/is-distinct-from-transact-sql?view=sql-server-ver16) · [Oracle DECODE](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/DECODE.html)

</details>

<details>
<summary>LPAD·RPAD·TRIM·SUBSTR</summary>

`LPAD`·`RPAD`에서 세 번째 인자를 생략하면 Oracle·PostgreSQL·MariaDB 10.11 이상에서 기본 공백 한 칸을 반영합니다. 예를 들어 MariaDB 10.11에서 MySQL로 옮길 때 `LPAD('7',3)`은 `LPAD('7',3, ' ')`이 됩니다. 표시 폭과 문자 수가 달라질 수 있는 입력은 별도로 검토합니다.

고정소수점 `POWER`에서 지수는 -38부터 38까지의 정수 상수 또는 값이 확정된 정수 바인딩을 받습니다. 0 이하의 지수는 밑이 0일 수 있으면 원문을 유지합니다. 음수 지수는 각 경로에서 밑과 결과의 절댓값이 모두 2의 -15승부터 15승 사이의 정수 거듭제곱으로 확인되어야 합니다.

예를 들어 `POWER(CAST(-2 AS DECIMAL(5,3)), -3)`의 결과 `-0.125`가 중간 계산에서 소수 둘째 자리로 줄어들면 바깥 `CAST`의 폭이 충분해도 변환하지 않습니다.

`TRIM`·`SUBSTR` 조합은 각 단계의 문자 범위와 명시 반환 폭을 검증합니다. PostgreSQL 포맷 인자 `pg_catalog.substr(TRIM(?), ?, ?)`에서 첫 바인딩은 문자열이고 다음 두 바인딩은 시작 위치와 길이입니다. 정수 인자의 실제 후보 범위가 양쪽 DB에서 같은 포맷을 만드는지 확인합니다.

`990MI`와 `990PR`로 표시한 숫자를 `TRIM` 후 다시 숫자로 읽을 때는 호출별 입력 범위를 확인하세요. 0 이상이면 양끝 공백을 제거할 수 있지만 음수에서는 뒤쪽 `-` 또는 양쪽 꺾쇠가 남습니다.

`UNION ALL`이나 `CASE`에서 나온 문자 후보는 최대 64개, 합계 UTF-16 코드 단위 4,096개까지 후속 조회에서 각각 확인합니다. 예를 들어 ` 007A `와 ` 012B `를 공백 제거 후 앞 세 자리만 숫자로 바꾸면 7과 12가 됩니다.

` 01XB `처럼 숫자로 읽을 수 없는 후보가 있으면 해당 구문을 보존합니다. 한도를 넘으면 길이와 타입 등으로 전체 범위의 안전성을 확인할 수 있는 경우에만 변환합니다.

PostgreSQL·MySQL·MariaDB 사이에서 양쪽 길이 단위가 `utf8-code-points`로 확인되면 `LPAD`·`RPAD`의 채움과 자르기도 코드 포인트 단위로 계산합니다. 예를 들어 `RPAD('한', 4, '가나')`의 결과는 `한가나가`입니다.

SQL의 공백 제거는 Java `trim()`과 달리 탭과 개행을 공백으로 간주하지 않습니다. 괄호나 정수 `CAST`로 감싼 위치·길이·패딩 폭·반복 수는 전달할 값과 타입이 확정되면 원래 바인딩 순서로 유지합니다. Oracle·Tibero에서 시작 위치 0은 첫 문자입니다.

음수 위치를 바인딩할 때는 양쪽 DB가 모두 뒤에서부터 세는 경우에만 같은 값을 사용합니다. Oracle·Tibero·MySQL·MariaDB에서 뒤부터 세는 음수 위치는 입력의 문자 수와 시작 문자를 확정할 수 있을 때만 양수 위치로 옮깁니다.

예를 들어 MySQL의 `SUBSTR('007 X', -4, 4)`는 PostgreSQL의 `pg_catalog.substr('007 X', 2, 4)`와 같은 네 문자를 선택합니다. 숫자나 날짜 포맷이 내부에 있으면 0 채움, 구분자, 시간 필드, 소수 자릿수와 공백을 확인합니다.

산술식과 `POWER` 결과도 명시한 중간 타입을 기준으로 분석합니다. 예를 들어 `990.99MI`로 표시한 `-7.2`에 양쪽 공백 제거를 적용하면 `7.20-`가 됩니다. 형식의 `D`처럼 세션에 따라 구분자가 달라지거나 반올림이 필요한 경우 보고서에 해당 조건이 표시됩니다.

[PostgreSQL 표현 형식](https://www.postgresql.org/docs/16/functions-formatting.html) · [Oracle 숫자 포맷 모델](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Format-Models.html)

방향이 지정된 `TRIM`은 제거할 문자와 방향을 유지합니다. SQL Server에서 한쪽의 공백을 제거하는 식은 `LTRIM` 또는 `RTRIM`으로 표현할 수 있습니다. 공백 외 문자를 방향과 함께 지정하면 호환성 수준과 문자 비교 의미를 확인하세요.

[SQL Server TRIM](https://learn.microsoft.com/en-us/sql/t-sql/functions/trim-transact-sql) · [PostgreSQL 문자열 함수](https://www.postgresql.org/docs/16/functions-string.html)

</details>

<details>
<summary>숫자·날짜 포맷</summary>

Oracle과 PostgreSQL 사이에서 `990.99PR`로 -7.2를 표시하면 앞에 공백 두 칸이 붙은 `<7.20>`이 됩니다. 양수 7.2에는 앞에 세 칸, 뒤에 한 칸이 붙습니다. `TRIM`으로 양끝 공백을 없애면 음수는 6자, 양수는 4자가 남습니다.

`FM99900`에 1부터 99999까지의 정수가 들어오면 출력은 2~5자리입니다. 1과 99999만 전달된다면 2자리와 5자리만 가능합니다. `SUBSTR`와 `LIKE` 조건에서도 이 차이를 유지합니다.

Oracle과 PostgreSQL 사이에서 과학 표기 `9.99EEEE`는 모든 입력의 유효 숫자를 반올림 없이 표시할 수 있어야 합니다. 지수 기호의 대소문자가 달라지면 해당 표시식에서만 원래 기호를 복원합니다.

음수가 없는 고정 폭 달러 표기는 `FM$000.00`과 `FM"$"000.00`의 통화 기호 위치, 필수 0과 소수 자릿수를 대조합니다. Oracle의 자릿수 없는 `FF`는 입력 타임스탬프의 소수 초 정밀도를 확인할 수 있어야 합니다.

고정 마스크 `0,000.00`은 부호 한 자리와 천 단위 구분자를 포함합니다. `0G000D00`은 호출에서 `NLS_NUMERIC_CHARACTERS`를 `.,`로 지정하면 같은 구분자를 사용합니다.

`,.`를 지정한 Oracle 호출은 PostgreSQL의 `pg_catalog.translate`로 두 기호를 동시에 바꿔 `0.007,20`처럼 표시합니다. 입력이 음수일 수 있으면 `TRIM` 뒤에도 부호 자리가 필요합니다.

Oracle 숫자 포맷의 `D`는 `NLS_NUMERIC_CHARACTERS`가 호출에 명시되면 소수점 기호를 확인할 수 있습니다. 예를 들어 `7.20`을 `000D00`으로 표시하고 `,.`로 지정한 뒤 `TRIM`과 `SUBSTR`로 자르면 `007,20`을 반환합니다.

이 경우 대상 SQL에서도 부호, 선행 0, 소수 자릿수와 소수점 기호를 대조합니다.

[Oracle TO_CHAR number](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/TO_CHAR-number.html) · [PostgreSQL 숫자 포맷](https://www.postgresql.org/docs/16/functions-formatting.html)

날짜 포맷의 요일은 PostgreSQL `D`에서 일요일이 1, `ID`에서 월요일이 1, MySQL·MariaDB `%w`에서 일요일이 0입니다. JSM은 확정된 `TIMESTAMP` 리터럴의 요일 값과 ISO 주차를 확인하고, 다른 번호 체계로 옮길 때 기존 출력값을 보존합니다.

예를 들어 2021년 1월 3일의 ISO 주차와 요일 번호를 조합하면 `2020-53 1/7`이 됩니다.

[PostgreSQL 날짜 포맷](https://www.postgresql.org/docs/16/functions-formatting.html) · [MySQL DATE_FORMAT](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html#function_date-format)

Oracle 또는 Tibero의 실제 실행 세션에서 `NLS_CALENDAR`가 `GREGORIAN`이고 `D`가 월요일에 1을 반환하면 해당 방향의 YAML에 `from-gregorian-week-start: monday` 또는 `to-gregorian-week-start: monday`를 `migration` 아래에 지정하세요.

Java API에서는 `gregorianWeekStarts(source, target)`를 사용합니다. 적용과 검증에 분석 때와 같은 YAML을 사용하세요. 격리 DB 검증은 해당 세션의 달력과 요일 번호를 직접 조회합니다.

[Oracle NLS_TERRITORY](https://docs.oracle.com/en/database/oracle/oracle-database/19/refrn/NLS_TERRITORY.html) · [Tibero NLS_CALENDAR](https://technet.tmax.co.kr/upload/download/online/tibero/pver-20240502-000002/reference/ch_initial_parameter.html)

문자열 연산에서 정수 바인딩이 여러 값을 가질 때는 검색 시작 위치, `SUBSTR` 시작·길이, `LPAD`·`RPAD` 폭, `REPEAT` 횟수를 문자열 입력과 조합해 확인합니다. 시작 위치가 바뀌는 자르기는 양쪽 DB의 문자 단위가 확인되어야 합니다.

한 호출에서 64개를 넘는 조합을 열거해야 하면 `TEXT_BRANCH_LIMIT`로 원문을 보존합니다. 예를 들어 `CHARINDEX('1','10000000001', ?)`에 1과 12만 들어오면 결과는 1과 0입니다.

1부터 12까지 모두 들어올 수 있으면 11도 반환할 수 있어 `DECIMAL(1,0)`에 들어가지 않습니다.

</details>

<details>
<summary>문자열 검색·길이·CAST</summary>

검색 함수는 검색어와 검색 대상의 순서를 구분합니다. `CHARINDEX(?, '0012')`를 `POSITION(? IN '0012')`로 바꾸면 바인딩 위치가 유지됩니다. 여러 값이 전달될 수 있으면 각 값의 검색 위치와 NULL 여부를 비교합니다. 어느 한 경로라도 결과 폭을 초과하면 원문을 유지합니다.

길이 함수는 문자 수, 바이트 수 및 끝 공백을 제외한 문자 수의 차이를 확인합니다. 예를 들어 PostgreSQL의 `CAST(pg_catalog.length('007 ') AS DECIMAL(3,1))`을 SQL Server로 옮기면 ASCII 문자열에 `DATALENGTH`를 적용해 `4.0`을 보존합니다.

바인딩도 호출자별 문자 수와 UTF-8 바이트 수, 후행 공백을 따로 확인합니다. ASCII 값에 공백이 포함되면 끝 공백을 제외하는 `LEN` 대신 `DATALENGTH`로 문자 수를 보존할 수 있습니다. 다국어 값이 섞여 같은 결과를 입증할 수 없거나 문자셋·SQL 모드가 미확정이면 원문을 유지하고 검토 사유를 표시합니다.

[PostgreSQL 문자열 함수](https://www.postgresql.org/docs/16/functions-string.html) · [SQL Server LEN](https://learn.microsoft.com/en-us/sql/t-sql/functions/len-transact-sql?view=sql-server-ver16) · [MariaDB LENGTH](https://mariadb.com/docs/server/reference/sql-functions/string-functions/length)

문자열 `CAST`는 입력 문자, 선언 타입과 길이 단위를 함께 확인합니다. `CAST('007 ' AS CHAR(6))`의 고정폭 결과에는 공백이 세 개 포함됩니다.

다국어 리터럴이나 Java에서 바인딩한 다국어 문자열을 옮기려면 양쪽의 UTF-8 연결·저장·반환 경로와 기본 길이 단위를 확인한 뒤 `migration.from-text-width`와 `migration.to-text-width`에 지정합니다. 예를 들어 `한🙂é `는 5개 코드 포인트이며 UTF-8에서는 11바이트입니다.

MySQL·MariaDB의 보조 문자에는 `utf8mb4`가 필요합니다. Java API는 `textWidths(TextWidth source, TextWidth target)`을 제공합니다.

[PostgreSQL 문자 타입](https://www.postgresql.org/docs/16/datatype-character.html) · [SQL Server 문자 타입](https://learn.microsoft.com/en-gb/sql/t-sql/data-types/char-and-varchar-transact-sql) · [Oracle 문자 타입](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Data-Types.html) · [MariaDB 유니코드 문자셋](https://mariadb.com/docs/server/reference/data-types/string-data-types/character-sets/unicode)

</details>

<details>
<summary>NULL·빈 문자열·문자열 연결</summary>

`NVL`, `ISNULL`, `IFNULL`과 `COALESCE`의 대응은 입력 타입, SQL NULL, 반환 `CAST` 및 반복 평가가 안전한지 확인합니다. 같은 행을 참조하는 여러 `CASE`가 인자인 경우 앞선 인자가 모두 NULL일 수 있는 행만 다음 결과 후보에 포함합니다.

각 인자의 원문과 평가 조건은 그대로 검증합니다. `COALESCE`에서 타입을 지정하지 않은 `NULL`은 나머지 인자로 타입을 확인합니다. 모든 인자가 `NULL`이면 반환할 타입을 명시하세요. 문자열 폭이 다르면 길이 단위와 실제 값이 최종 `CAST`에 들어가는지 확인합니다.

소수 초 정밀도가 섞인 경우 `NULL_CHOICE_FRACTION_REQUIRED`는 중간 계산에서 값이 바뀔 수 있다는 뜻입니다. 예를 들어 `.123000`은 밀리초까지 표현해도 값이 같지만 `.123001`은 다릅니다. 최종 반환 타입에는 원래 정밀도가 필요합니다.

`WHERE`를 통과한 행을 모두 확인할 수 있으면 `CASE`와 `COALESCE`의 반환 범위를 좁힙니다. 선택되지 않은 인자도 원본과 대조합니다.

예를 들어 Oracle의 `CAST(NVL(CAST(NULL AS NUMBER(6,2)), CAST(12.30 AS NUMBER(6,2))) AS NUMBER(6,2))`은 PostgreSQL에서 같은 폭과 소수 두 자리를 가진 `NUMERIC`과 `COALESCE`로 대응합니다.

[Oracle NVL](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/NVL.html) · [PostgreSQL 조건식](https://www.postgresql.org/docs/16/functions-conditional.html) · [MySQL 조건 함수](https://dev.mysql.com/doc/refman/8.0/en/flow-control-functions.html) · [SQL Server COALESCE](https://learn.microsoft.com/en-us/sql/t-sql/language-elements/coalesce-transact-sql?view=sql-server-ver16)

[MySQL](https://dev.mysql.com/doc/refman/8.0/en/regexp.html)·[MariaDB](https://mariadb.com/docs/server/reference/sql-functions/string-functions/regular-expressions-functions/regexp)의 `REGEXP`와 `RLIKE`는 값이 ASCII 숫자로만 구성된 비어 있지 않은 문자열이거나 SQL NULL인 경우에 고정 패턴을 검사합니다.

예를 들어 `'0012' REGEXP '^0[0-9].2$'`는 PostgreSQL에서 `'0012' LIKE '0__2'`가 됩니다. 숫자, 한 자리(`.`, `[0-9]`), 고정 반복(`{n}`), 처음과 끝(`^`, `$`)을 조합할 수 있습니다. 예를 들어 `^0{2}[0-9]{2}$`는 `00__`에 대응합니다.

고정 횟수는 앞에 0이 없는 1~255입니다. 패턴 길이와 반복을 펼친 자릿수는 각각 최대 256입니다. `[0-45-9]`처럼 0부터 9까지 모두 포함하는 범위와 목록은 `[0-9]`와 같은 조건으로 처리합니다. ASCII 숫자만 가능한 입력에서 `[^1-9]`는 `0`과 같습니다.

`[0-8]`처럼 여러 숫자를 선별하는 집합은 원문을 유지합니다. `[0-9]` 뒤에는 한 곳에 한해 `*`, `+`, `?`, `{m,}`, `{m,n}`을 사용할 수 있습니다. `[0-9]?`는 `[0-9]{0,1}`과 같은 길이 검사를 거칩니다. 가변 반복의 최솟값은 0부터, 유한한 최댓값은 1부터 255까지입니다.

`^00[0-9]{1,3}12$`를 `00_%12`로 바꾸려면 모든 입력이 최대 7자리임을 확인해야 합니다. 8자리인 `00999912`도 들어올 수 있으면 원문을 유지합니다. `^00[0-9]+12$`는 `00_%12`로 변환해 가운데 숫자 한 자리 이상을 요구합니다.

동적 패턴, 다른 가변 반복 또는 입력 범위를 확인할 수 없는 경우는 검토 대상으로 남깁니다.

`LOWER`·`UPPER`와 `LIKE`는 문자 비교 방식과 결과를 함께 확인합니다. 예를 들어 ASCII 값에 대한 PostgreSQL의 `('A_07' COLLATE "C") LIKE 'A!_%' ESCAPE '!'`는 SQL Server에서 `Latin1_General_100_BIN2`를 사용해 같은 문자열을 찾습니다.

SQL Server의 대괄호 구문, 끝 공백이나 로케일에 민감한 문자로 결과가 달라질 수 있는 식은 검토 대상으로 표시합니다.

[PostgreSQL 패턴 검색](https://www.postgresql.org/docs/16/functions-matching.html) · [SQL Server LIKE](https://learn.microsoft.com/en-us/sql/t-sql/language-elements/like-transact-sql?view=sql-server-ver16)

문자열 연결은 `CONCAT`과 연결 연산자의 피연산자 순서, 끝 공백, 결과 길이와 NULL을 검증합니다.

예를 들어 PostgreSQL의 `CAST('0' || '0' || '7 ' AS VARCHAR(4))`은 MySQL에서 `CAST(CONCAT(CONCAT('0', '0'), '7 ') AS CHAR(4))`에 해당합니다. 빈 문자열이 SQL NULL로 바뀌거나 NULL인 인자가 연결 결과를 바꾸는 경우를 구분합니다.

`CONCAT_WS`의 구분자와 NULL 생략 위치, `REPEAT`와 `REPLICATE`의 상수 반복 횟수도 대조합니다.

[SQL Server CONCAT_WS](https://learn.microsoft.com/en-us/sql/t-sql/functions/concat-ws-transact-sql?view=sql-server-ver16)는 2017 이상에서 사용합니다.

[PostgreSQL 문자열 함수](https://www.postgresql.org/docs/16/functions-string.html) · [Oracle 연결 연산자](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Concatenation-Operator.html)

</details>

<details>
<summary>날짜 차이와 시간 정밀도</summary>

시간대가 없는 값의 연·분기·월 차이는 날짜와 시각까지 비교합니다. 1월 31일부터 2월 말일까지는 달 경계를 지났더라도 한 달이 온전히 경과하지 않아 원문을 유지합니다. 시각만 전달한 JDBC 인자에는 날짜를 붙이지 않으며, 분기별 시각이 자정 양쪽에 걸치면 양쪽 범위를 모두 고려합니다.

[PostgreSQL date_trunc](https://www.postgresql.org/docs/16/functions-datetime.html#FUNCTIONS-DATETIME-TRUNC)와 [SQL Server DATETRUNC](https://learn.microsoft.com/en-us/sql/t-sql/functions/datetrunc-transact-sql?view=sql-server-ver16)의 상호 변환은 시간대 없는 `TIMESTAMP(p)`와 `DATETIME2(p)`의 반환 정밀도를 대조합니다.

SQL Server 2022 이상에서 월요일 시작 주는 `ISO_WEEK`로 대응합니다. 세션에 따라 시작 요일이 달라지는 `WEEK`는 별도로 검토하세요. 예를 들어 소수 초 6자리 값을 초 단위로 절삭한 뒤 0자리로 반환하거나 밀리초로 절삭한 뒤 3자리로 반환할 수 있습니다.

시간 간격을 더하는 경우 입력과 중간 연산에서 보존할 수 있는 자릿수도 확인합니다.

SQL Server의 [DATEDIFF_BIG](https://learn.microsoft.com/en-us/sql/t-sql/functions/datediff-big-transact-sql?view=sql-server-ver16)은 2016 이상에서 시간 단위의 경계를 지난 횟수를 `bigint`로 반환합니다.

MySQL·MariaDB의 `TIMESTAMPDIFF`와 변환할 때는 온전히 경과한 단위 수와 경계 통과 횟수가 같은지 확인합니다. 예를 들어 하루 차이를 마이크로초로 계산하면 86,400,000,000이므로 SQL Server 대상에서는 `DATEDIFF_BIG`이 필요합니다.

원본 `DATEDIFF`에서 이미 오버플로가 발생하는 경우에는 원문을 유지합니다.

명시 정밀도를 가진 시간대 없는 날짜·시간은 같은 값을 반환하는 대상 날짜·시간 타입으로 변환합니다. 예를 들어 시간대 없는 소수 초 3자리 표현식을 6자리 저장 열에 대입할 때 양쪽 날짜 범위와 타입이 맞으면 표현식은 3자리로 유지합니다.

예를 들어 PostgreSQL의 `CAST(TIMESTAMP '2024-02-29 07:08:09.1200' AS TIMESTAMP(4))`은 SQL Server의 `CAST('2024-02-29T07:08:09.1200' AS DATETIME2(4))`로 대응합니다.

대상 타입이 선언 정밀도를 지원하지 않거나 자동 변환에 필요한 리터럴 구간 안에 주석이 있으면 검토 항목으로 남깁니다.

[PostgreSQL 날짜·시간 타입](https://www.postgresql.org/docs/16/datatype-datetime.html) · [SQL Server datetime2](https://learn.microsoft.com/en-us/sql/t-sql/data-types/datetime2-transact-sql?view=sql-server-ver16) · [MariaDB 소수 초](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/microseconds-in-mariadb)

날짜 전용 `DATE`와 시각 전용 `TIME`은 각 타입의 반환 계약을 따릅니다. Oracle·Tibero의 `DATE`에 들어갈 수 있는 시·분·초를 보존할 근거가 필요한 경우 보고서를 확인하세요. 변환 검증은 타입, 날짜·시간 정밀도와 SQL NULL 계약을 대조합니다.

[Oracle 날짜·시간 타입](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Data-Types.html) · [Tibero SQL 참조 안내서](https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=42)

</details>

<details>
<summary>날짜 필드·월말·간격 계산</summary>

`EXTRACT`와 `DATEPART`는 추출 단위, 반환 숫자 타입과 실제 소수 초를 대조합니다. PostgreSQL의 `EXTRACT(MICROSECONDS …)`는 전체 초를 포함하며 SQL Server의 `DATEPART(microsecond, …)`는 소수 초 부분을 반환합니다. 값이 달라지는 식은 원문을 유지합니다.

[PostgreSQL 날짜·시간 함수](https://www.postgresql.org/docs/16/functions-datetime.html) · [SQL Server DATEPART](https://learn.microsoft.com/en-us/sql/t-sql/functions/datepart-transact-sql?view=sql-server-ver16)

같은 열에서 파생한 두 시각의 차이는 고정 간격과 계산 단위를 확인합니다. 120분은 정확히 2시간이지만 119분은 시작 시각에 따라 통과한 시각 경계의 수가 달라질 수 있습니다.

1월 31일에 2개월 또는 4개월만 더하는 호출은 각각 3월 31일과 5월 31일에 도달합니다. 2~4개월 범위라면 4월 30일로 조정되는 3개월도 포함됩니다. 월 경계 수와 실제 경과 개월 수를 비교할 때 이 차이를 확인합니다.

명시 타입과 정수 간격을 사용하는 `DATEADD`·`TIMESTAMPADD`·`INTERVAL` 연산은 음수 오프셋, 반환 타입과 소수 초를 대조합니다.

SQL Server의 `DATEADD(MILLISECOND, ?, …)`에 정수 범위와 시각 정밀도 근거가 있으면 MySQL·MariaDB의 `TIMESTAMPADD(MICROSECOND, ?*1000, …)`로 변환합니다. 역방향은 배율과 피연산자의 범위를 다시 확인합니다.

간격의 절댓값은 단위 변환 후 최대 999,999,999이며 대상 문법과 날짜 범위에 따라 더 작아질 수 있습니다. 같은 열을 기준으로 월·연을 이동한 경우에는 월말 보정과 윤일이 경계 수와 경과 단위 수에 미치는 영향을 확인합니다.

예를 들어 `2024-02-29 07:08:09.123456`에서 하루를 빼면 `2024-02-28 07:08:09.123456`입니다. 월말이나 윤년으로 한쪽 DB에서만 날짜를 조정하거나 오류가 나면 검토 항목으로 표시합니다.

[PostgreSQL 날짜·시간 연산](https://www.postgresql.org/docs/16/functions-datetime.html) · [Oracle 날짜·시간 데이터 타입](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/Data-Types.html) · [MariaDB TIMESTAMPADD](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/timestampadd)

날짜 입력의 예로 PostgreSQL의 `pg_catalog.to_date('29.02.2024', 'DD.MM.YYYY')`는 SQL Server에서 `convert(DATE, '29.02.2024', 104)`로 대응합니다. 4자리 연도를 포함한 입력 폭과 실제 유효 날짜를 검사합니다.

두 자리 연도, 유효하지 않은 날짜, 기본 형식이나 SQL 모드에 따라 결과가 달라지는 값은 검토 항목으로 표시합니다.

[PostgreSQL 날짜 입력 포맷](https://www.postgresql.org/docs/16/functions-formatting.html) · [SQL Server CONVERT](https://learn.microsoft.com/en-us/sql/t-sql/functions/cast-and-convert-transact-sql?view=sql-server-ver16) · [MariaDB STR_TO_DATE](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/str_to_date)

</details>

<details>
<summary>현재 시각과 시간대</summary>

현재 시간을 반환하는 함수는 문장·트랜잭션·함수 호출의 평가 시점을 구분합니다.

PostgreSQL에서는 [AT TIME ZONE과 동등한 timezone 함수](https://www.postgresql.org/docs/16/functions-datetime.html#FUNCTIONS-DATETIME-ZONECONVERT)의 명시적 UTC 표현도 인식합니다.

예를 들어 CAST(pg_catalog.timezone('UTC', pg_catalog.statement_timestamp()) AS TIMESTAMP(6))은 문장 시작 시각을 사용합니다.

PostgreSQL의 `pg_catalog.statement_timestamp()`를 시간대 없는 `TIMESTAMP(6)`으로 변환할 때는 `AT TIME ZONE 'UTC'` 또는 UTC 세션 근거가 필요합니다. `CURRENT_TIMESTAMP`는 트랜잭션 시작 시각이므로 문장 시각으로 대체하지 않습니다.

MySQL 8.0과 MariaDB 10.11 간에 현지 시각을 그대로 유지하려면 양쪽 세션의 실제 고정 시차를 지정합니다. 예를 들어 두 세션이 모두 한국 표준시로 고정되어 있다면 `from-session: {timezone: "+09:00"}`과 `to-session: {timezone: "+09:00"}`을 사용합니다.

단일 문장 제출과 시각 재정의 여부를 확인한 경우에만 적용합니다. 서버 기본값이나 지역 이름만으로 고정 시차를 추정하지 않습니다.

단일 문장 제출과 서버 시각 사용이 확인된 MySQL·MariaDB의 `UTC_TIMESTAMP(6)`은 PostgreSQL의 `pg_catalog.statement_timestamp() AT TIME ZONE 'UTC'`와 대조할 수 있습니다.

세션 시각을 읽는 `NOW(6)`은 원본 세션의 `timezone`이 `UTC` 또는 `+00:00`으로 확인되어야 같은 변환을 적용합니다.

MySQL 8.0과 MariaDB 10.11 사이에서 원본 세션이 UTC이고 대상의 UTC 설정이 확인되지 않으면 `NOW`·`CURRENT_TIMESTAMP`·`LOCALTIME`·`LOCALTIMESTAMP`를 `UTC_TIMESTAMP`로 바꿉니다.

두 기준 버전 사이에서는 별도 `CAST` 없이도 `DATETIME` 반환 계약을 확인합니다. `NOW() AS observed`는 초까지, `NOW(3) AS observed`는 밀리초까지 유지합니다.

[MariaDB의 시각 함수 반환 타입](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/now)은 11.7부터 구분됩니다.

양쪽 환경이 이 조건을 충족하면 YAML의 `migration.from-statement-clock`, `migration.to-statement-clock`에 각각 `server`를 지정합니다.

[PostgreSQL 현재 시각](https://www.postgresql.org/docs/16/functions-datetime.html) · [MySQL 날짜·시간 함수](https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html) · [MariaDB UTC_TIMESTAMP](https://mariadb.com/docs/server/reference/sql-functions/date-time-functions/utc_timestamp)

현지 문장 시각을 유지하려면 실제 고정 시차를 지정하세요.

예를 들어 MySQL·MariaDB에서 세션의 `timezone`이 `+05:45`이고 소수 초 6자리를 유지하는 `NOW(6)`은 PostgreSQL에서 `pg_catalog.statement_timestamp() AT TIME ZONE INTERVAL '+05:45'`로 표현합니다.

`pg_catalog.timezone(INTERVAL '+05:45', pg_catalog.statement_timestamp())`에도 같은 기준을 적용합니다. 역방향의 0이 아닌 시차는 대상 세션 시차와 같아야 합니다. PostgreSQL에서 `INTERVAL '05:45:00'`처럼 초가 0인 시차도 인식합니다.

시차가 0이면 대상 세션과 무관하게 `UTC_TIMESTAMP(6)`을 사용합니다. 초 단위 차이는 버리지 않습니다.

[고정 시차와 시간대 이름의 차이](https://www.postgresql.org/docs/16/functions-datetime.html#FUNCTIONS-DATETIME-ZONECONVERT) 때문에 이름이 있는 지역 시간대를 현재 시차로 대체하지 않습니다.

</details>

<details>
<summary>JSON 연산자와 경로</summary>

PostgreSQL의 `?| ARRAY['a', 'b']`는 두 키 중 하나 이상, `?& ARRAY['a', 'b']`는 두 키 모두가 존재하는지 검사합니다. MySQL·MariaDB의 `JSON_CONTAINS_PATH`에서 각각 `'one'`, `'all'`에 대응합니다.

최상위 객체의 키 1~64개에 대해 고정 키와 값 후보가 확인된 NULL 불가 바인딩을 함께 처리하고 키 순서와 사이의 주석을 유지합니다. 키가 하나이면 두 조건 모두 단일 키 검사로 변환합니다. MySQL과 MariaDB 사이에서는 여러 고정 경로에 포함된 객체와 배열의 구조도 함께 확인합니다.

JSON 값이 `null`이어도 해당 키는 존재합니다. pgJDBC의 PreparedStatement에서는 각각 `??|`, `??&`를 사용하세요.

[PostgreSQL 12 이상](https://www.postgresql.org/docs/12/functions-json.html)에서 객체의 `@? '$.k'`는 SQL Server의 `JSON_PATH_EXISTS` 또는 MySQL·MariaDB의 `JSON_CONTAINS_PATH`로 옮길 수 있습니다.

키 `k`의 값이 JSON `null`이어도 존재하는 키입니다. 중첩 경로 `$.row[0].n`이나 루트 배열 `$[0]`은 모든 비NULL 문서에서 각 단계의 객체·배열 구조가 확인되어야 합니다. PostgreSQL로 옮길 때 단일 키에는 `?`, 중첩 경로와 배열 인덱스에는 `@?`를 사용합니다.

JDBC 준비문에서는 각각 `??`, `@??`로 표기합니다. 필터, 와일드카드, 암묵적 배열 확장과 중간 경로 누락은 자동 변환하지 않습니다.

SQL Server의 `JSON_PATH_EXISTS`와 MySQL·MariaDB의 `JSON_CONTAINS_PATH` 사이에서는 `$.row[0].code`처럼 객체와 배열이 섞인 고정 경로의 존재 여부도 대조합니다. 이 경로 전체를 PostgreSQL 최상위 키 연산자 하나로 바꾸지 않습니다.

JSON 객체의 최상위 키가 존재하는지 검사할 때는 값이 JSON `null`이어도 키가 존재합니다.

[PostgreSQL](https://www.postgresql.org/docs/16/functions-json.html)의 `CAST(? AS jsonb) ?? 'k'`처럼 JDBC에서 연산자를 이스케이프한 경우 첫 번째 `?`만 바인딩입니다.

같은 조건은 [SQL Server 2022](https://learn.microsoft.com/en-us/sql/t-sql/functions/json-path-exists-transact-sql?view=sql-server-ver16)에서 `JSON_PATH_EXISTS(?, '$.k') = 1`, [MySQL](https://dev.mysql.com/doc/refman/8.0/en/json-search-functions.html)과 [MariaDB](https://mariadb.com/docs/server/reference/sql-functions/special-functions/json-functions/json_contains_path)에서 `JSON_CONTAINS_PATH(?, 'one', '$.k') = 1`로 표현합니다.

PostgreSQL 키 연산자의 배열 값 검색은 별도 검토가 필요합니다.

고정 JSON 경로 `$."a.b"[0]."Order Id"`는 PostgreSQL에서 `'a.b', '0', 'Order Id'`로 옮깁니다. `$.a.b`와 `$."a.b"`는 추출값이 같아도 서로 다른 경로입니다.

인용 키는 영문자 또는 밑줄로 시작하고 영문자·숫자·밑줄·점·공백·하이픈으로 구성된 64자 이내의 고정 키에 적용합니다. 동적으로 조립하는 키에는 점과 공백, 하이픈을 허용하지 않습니다.

명시 반환 폭을 사용하는 JSON 문자열 조회는 객체 멤버와 배열 인덱스를 대조합니다. `$."0"`은 이름이 `0`인 객체 키이고 `$[0]`은 배열의 첫 항목입니다. PostgreSQL에서 SQL Server로 옮길 때 `a.b`처럼 점이 든 고정 키와 배열 첨자, 이름 바인딩을 한 경로에 섞어 쓸 수 있습니다.

[PostgreSQL의 음수 배열 첨자](https://www.postgresql.org/docs/16/functions-json.html)는 끝에서부터 셉니다.

예를 들어 모든 비NULL 문서에서 `records` 배열의 길이가 3이면 `'records', '-1', 'code'`는 `$.records[2].code`에 해당합니다. 고정 첨자 `-1`부터 `-999`까지 각 배열에서 계산한 위치가 0~999 범위이고 모든 후보에서 같아야 합니다.

배열 길이가 다르거나 유효한 위치를 확인할 수 없으면 원문을 유지합니다. 동일한 `VARCHAR(n)`으로 직접 반환하고 양쪽 길이 단위를 명시한 경우, 모든 비NULL 후보가 후행 공백 없는 인쇄 가능 ASCII이면 문자 수와 UTF-8 바이트 수를 대조합니다. 이 판단은 테이블 열의 선언 길이에는 적용하지 않습니다.

예를 들어 `JSON_VALUE`의 `$.records[1].code`는 PostgreSQL의 `jsonb_extract_path_text`에서 `'records', '1', 'code'`에 해당합니다. JSON 문서 자체는 그대로 두며 누락, JSON `null`, SQL `NULL`, 문자열 `"null"`을 구분합니다.

문서 인자가 바인딩이면 확인된 문자열이나 명시적 SQL NULL을 분석에 사용하고 파라미터 위치는 유지합니다.

PostgreSQL의 객체 멤버 이름 매개변수는 [SQL Server 2017 이상](https://learn.microsoft.com/en-us/sql/t-sql/functions/json-value-transact-sql?view=sql-server-ver16)에서 `CONCAT('$.', ?)`로 경로를 구성합니다.

경로가 여러 단계라면 각 이름을 분리합니다. 예를 들어 `?, 'user', ?`는 `CONCAT('$.', ?, '.', 'user', '.', ?)`로 변환하며 원래 두 바인딩의 순서를 유지합니다. 문서와 이름 후보의 조합을 최대 64개까지 대조하며 이름이 NULL이거나 중첩 경로를 포함하면 이 규칙을 적용하지 않습니다.

JSON 숫자와 불리언은 같은 글자를 담은 문자열과 구분합니다. 반환 폭과 소수 자릿수를 보존할 근거가 부족하면 원문을 유지합니다. MySQL에서 `JSON_VALUE`를 사용하려면 8.0.21 이상이 필요합니다.

[PostgreSQL JSON 함수](https://www.postgresql.org/docs/16/functions-json.html) · [MySQL JSON_VALUE](https://dev.mysql.com/doc/refman/8.0/en/json-search-functions.html) · [Tibero JSON_VALUE](https://tmaxtibero.blog/wp-content/uploads/2025/01/Tibero_7_SQL-%EC%B0%B8%EC%A1%B0-%EC%95%88%EB%82%B4%EC%84%9C-SQL-Reference-Guide_v7.2.2.pdf#page=227)

</details>

<details>
<summary>연속 형변환과 바이너리</summary>

PostgreSQL의 `7::INT::BIGINT`처럼 연속된 형변환은 대상의 타입과 값 범위를 확인한 뒤 `CAST(CAST(7 AS INT) AS BIGINT)`처럼 같은 순서로 변환합니다. `?` 바인딩은 같은 위치의 피연산자로 남고 문자열과 주석 안의 `::`는 변경하지 않습니다.

[PostgreSQL 형변환](https://www.postgresql.org/docs/16/sql-expressions.html#SQL-SYNTAX-TYPE-CASTS)

16진수 바이너리 입력은 원래 데이터 표기를 보존하며 바이트 길이와 순서를 검증합니다. 예를 들어 `HEXTORAW('00aBff')`의 값은 SQL Server에서 `CONVERT(VARBINARY(3), '00aBff', 2)`에 대응합니다.

[Oracle HEXTORAW](https://docs.oracle.com/en/database/oracle/oracle-database/19/sqlrf/HEXTORAW.html) · [PostgreSQL 바이너리 함수](https://www.postgresql.org/docs/16/functions-binarystring.html) · [SQL Server CONVERT](https://learn.microsoft.com/en-us/sql/t-sql/functions/cast-and-convert-transact-sql?view=sql-server-ver16)

</details>

#### 스크립트와 주석

<details>
<summary>클라이언트 명령과 스크립트 경계</summary>

SQL Server 스크립트에서 독립된 `SELECT`, `INSERT`, `UPDATE`, `DELETE`가 세미콜론 없이 이어지면 각 문장을 분석하고 다른 DB로 옮길 때 필요한 세미콜론을 앞 문장의 마지막 토큰 뒤에 넣습니다.

CTE와 이를 사용하는 문장, `INSERT … SELECT`, `UNION ALL`로 연결된 조회와 하위 조회는 분리하지 않습니다. 어느 한쪽이라도 검증에 실패하면 구분자 삽입을 포함해 연속 문장 전체를 보호합니다.

SQL Server 스크립트에서 `:setvar` 등 sqlcmd 명령과 `$(이름)`이 함께 발견되면 [스크립팅 변수](https://learn.microsoft.com/en-us/sql/tools/sqlcmd/sqlcmd-use-scripting-variables?view=sql-server-ver16)의 값은 읽거나 치환하지 않습니다.

문자열이나 주석 안에서도 실행 경계를 확정할 수 없으면 해당 구문부터 분석을 보류하고 파일 변경을 차단합니다. `GO`만으로는 sqlcmd 환경을 가정하지 않습니다.

PostgreSQL 스크립트에서는 [psql 명령](https://www.postgresql.org/docs/16/app-psql.html)의 인용된 인자와 같은 행에서 재개되는 SQL을 구별합니다.

`\if`, `\elif`, `\else`, `\endif` 뒤의 `\\`는 명령 인자를 끝내며, 이어지는 SQL은 그 시점의 조건부 실행 범위에 속합니다. `\:`로 이스케이프한 콜론은 명령 인자로 보존합니다.

`COPY FROM STDIN`을 세미콜론이나 단독 `\g`·`\gx`로 제출하거나 `\copy ... FROM STDIN`을 사용하면 다음 행부터 단독 `\.` 행 또는 파일 끝까지 데이터로 보존합니다.

[psql 명령과 데이터 입력](https://www.postgresql.org/docs/16/app-psql.html)을 참고하세요.

[MySQL 8.0](https://github.com/mysql/mysql-server/blob/8.0/sql/sql_lex.cc#L1732-L1737)과 [MariaDB 10.11](https://github.com/MariaDB/server/blob/10.11/sql/sql_lex.cc#L2276-L2281)의 서버 렉서는 한 줄 주석을 LF에서 끝냅니다.

단독 CR 뒤에 있는 비활성 SQL은 대상에서도 주석으로 유지합니다. 반대 방향에서 실행할 SQL이 주석에 포함될 위험이 있으면 `COMMENT_EXECUTION_BOUNDARY_CHANGED`로 적용을 막습니다. 파일의 줄바꿈은 변경하지 않습니다.

</details>

<details>
<summary>일반 주석과 실행형 주석</summary>

원본의 일반 주석이 MySQL·MariaDB에서 실행될 수 있다면 블록이 행 끝에서 닫힐 때 각 행 앞에 #을 붙여 실행을 막습니다. 중첩 규칙 차이로 주석이 일찍 닫히거나 다음 SQL을 가리는 경우에도 행 끝에서 닫힌 블록만 대상 DB의 행 주석으로 바꿉니다. 빈 행을 포함해 각 행이 대상 SQL에서도 일반 주석인지 확인합니다.

주변 SQL과 줄바꿈, 주석 본문은 그대로 둡니다. 세미콜론이 주석에 포함되거나 `--{item}`이 매퍼에서 `#{item}` 바인딩이 되면 변경을 차단합니다.

MySQL과 MariaDB에서 `/*!40101 ... */` 같은 실행형 주석은 두 서버의 버전 조건을 먼저 확인합니다. 양쪽 모두 활성인 본문은 주변 SQL과 함께 분석합니다.

원본에서는 비활성이지만 대상에서는 활성인 버전 주석은 뒤에 같은 줄의 실행 구문이 없고 클라이언트 경계까지 안전할 때만 각 행을 `#` 주석으로 보호합니다. 닫는 구분자 뒤에 공백·탭만 있으면 그 바이트도 본문과 별도로 대조합니다. 버전 번호와 본문, 개행을 그대로 두고 대상에서 모든 행이 비활성인지 다시 확인합니다.

원본에서 실행되는 내용이 사라지거나 버전 판정이 불분명하면 원문을 유지합니다. 본문에 바인드나 문장 구분자가 있으면 드라이버와 클라이언트의 처리 경계를 확인하세요.

</details>

[↑ 작업별 목차](#기능별-바로가기)

## 12. 빌드 및 배포

### 버전과 호환 범위

Java API, CLI와 YAML 설정은 실행할 JAR 버전의 계약을 따릅니다. 버전을 변경할 때는 `--help`와 `init-config`로 옵션 및 설정 키를 확인하고 기존 파일을 보존한 채 새 계획을 생성하세요. API 소비자는 같은 버전의 라이브러리로 컴파일하고 실행하세요.

| JSON 필드 | 확인할 내용 |
| --- | --- |
| `version` | 계획을 생성한 JSM 버전. 검증과 적용에는 같은 제품 버전을 사용합니다. |
| `schemaVersion` | 작업 경로 하나는 1, 여러 작업 경로나 참조 경로가 있으면 2입니다. 형식 1의 파일 계획에는 `source`, 형식 2에는 `sources`와 `referenceRoots`가 있습니다. |
| `ruleVersion` | 적용한 변환 규칙의 식별자입니다. 규칙이 바뀌면 계획을 다시 생성하세요. |
| `configurationHash` | 분석 설정의 일치 여부를 판단합니다. 기존 계획의 값을 편집하지 마세요. |

`compare`는 같은 버전·방향·설정·경로 범위의 보고서를 대조합니다. 변경 건수와 범위가 맞지 않는 파일은 원래 입력에서 다시 생성하세요.

개발은 JDK 21 및 Gradle Wrapper로 수행하며 제품 대상은 Java 8입니다. VS Code의 Java Extension Pack, Gradle for Java를 이용할 수 있습니다.

`./gradlew check`는 통합 검증, `./gradlew releaseJar`는 독립 JAR 생성에 사용합니다(Windows는 `gradlew.bat`). 제품 버전은 단일 빌드 버전 정본에서 가져옵니다.

GitHub Actions의 Ubuntu/Windows × Java 8/11/17/21 실행 호환성 행렬이 성공한 main push 또는 정식 버전 tag에서 하나의 공식 Artifact와 SHA256SUMS.txt를 생성합니다. Artifact 보존 기간은 90일이며 GitHub Release 게시와는 별도입니다.
