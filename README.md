![Java SQL Migration Kit (JSM) · 6종 DB, 30방향, 오프라인 실행, Java 8 이상](doc/images/jsm.svg)

<div align="center">

**Java 프로젝트의 SQL을 새 데이터베이스에 맞게 바꾸고, 변경된 줄만 Git에서 확인하세요.**

[**실행 JAR 다운로드**](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest) · [내 프로젝트에 적용](#quick-start) · [사용자 가이드](doc/USER-GUIDE.md) · [엔진 구조와 소스](#아키텍처)

</div>

**Java SQL Migration Kit(JSM)**는 폴더 하나를 지정하면 SQL 파일, Java 문자열, MyBatis·iBATIS 매퍼에 흩어진 쿼리를 찾아 변환합니다. 직접 판단해야 할 항목은 이유와 함께 보고서에 모아 줍니다. DB 계정이나 서버 연결 없이 로컬에서 JAR 하나로 실행합니다.

## Oracle → PostgreSQL 변환 예시

```diff
-SELECT /* NUMBER */ CAST(12.50 AS NUMBER(9,2)) AS "Rate" FROM SYS.DUAL;
+SELECT /* NUMBER */ CAST(12.50 AS NUMERIC(9,2)) AS "Rate";
```

같은 `NUMBER`가 두 번 나오지만 **타입만 바뀌고 주석은 남습니다.** PostgreSQL에서 필요 없는 `FROM SYS.DUAL`은 사라지고, 소수 자릿수와 Java에서 읽는 컬럼 이름 `"Rate"`는 유지됩니다.

<details>
<summary><strong>프로젝트 없이 직접 해보기</strong> · 파일 수정 없이 변환된 SQL만 출력</summary>

[설치 안내](doc/USER-GUIDE.md#설치-및-무결성-확인)에 따라 `jsm.jar`를 준비하고 PowerShell 또는 Linux 터미널에서 아래 한 줄을 실행하세요.

```shell
echo 'SELECT /* NUMBER */ CAST(12.50 AS NUMBER(9,2)) AS "Rate" FROM SYS.DUAL;' | java -jar jsm.jar c -i -f oracle -t postgresql --include-sql-text -q
```

위 예시에서 `+`로 표시한 SQL이 출력됩니다. `--include-sql-text`는 SQL 원문을 출력하므로 공유 로그에 민감한 쿼리가 남지 않도록 주의하세요.

</details>

## Quick Start

[Java 8 이상에서 JAR 준비하기](doc/USER-GUIDE.md#설치-및-무결성-확인) · `project`만 폴더나 파일 경로로 바꾸세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -A
```

> **`-A`는 원본에 바로 적용합니다.** 먼저 확인하려면 마지막 `-A`를 빼세요. 검토할 SQL이 있으면 기본적으로 전체 적용을 보류합니다.

폴더는 하위 파일까지, 파일은 지정한 하나만 처리합니다. `APPLIED`가 표시되면 `git diff`로 확인하세요. [실행 보고서](doc/USER-GUIDE.md#실행-결과-확인)는 `.jsm/runs/<실행 ID>/report.html`에 저장됩니다.

[파일 하나만 변환](doc/USER-GUIDE.md#sql-파일-하나만-바꾸기) · [상황별 명령 복사](doc/USER-GUIDE.md#상황별-명령-복사하기) · [전체 옵션](doc/USER-GUIDE.md#4-cli-명령)

## JSM으로 무엇을 확인할 수 있나요?

| 개발자가 확인할 질문 | JSM이 확인하는 내용 |
| --- | --- |
| **이 쿼리는 어디에서 쓰일까?** | Java 호출부와 매퍼 ID, 여러 쿼리가 공유하는 SQL 조각을 연결해 변경의 영향을 추적합니다. |
| **결과를 기존 코드가 그대로 읽을 수 있을까?** | 함수 반환 타입과 정밀도, 컬럼 이름, 파라미터 순서와 동적 SQL 분기를 대조합니다. |
| **무엇부터 검토하면 될까?** | 자동으로 바꾸기 어려운 SQL은 원문을 유지합니다. HTML·Excel 보고서에서 위치와 사유, 필요한 정보를 확인할 수 있습니다. |
| **변경을 되돌릴 수 있을까?** | 적용 전 파일을 백업하고 변경 기록을 남깁니다. [복구](doc/USER-GUIDE.md#원본으로-되돌리기)할 때는 적용 뒤 편집한 내용이 있는지 먼저 확인합니다. |

## 아키텍처

![JSM 공통 엔진이 파일과 DB 조건을 읽고 원문 위치와 SQL 의미를 분석한 뒤 검증 결과에 따라 변경 계획과 원문 유지로 나누는 과정](doc/images/engine.svg)

CLI와 Java API가 **같은 변환 엔진**을 사용합니다. 원본과 대상 DB에 맞는 문법 규칙을 각각 선택하고, 변환한 SQL을 대상 문법으로 다시 분석합니다. 실제 DB에 쿼리를 실행하지 않는 정적 검증입니다.

<details>
<summary><strong>개발자를 위한 소스 탐색</strong> · SQL을 읽고 검증한 뒤 파일에 반영하기까지</summary>

| 단계 | 설계에서 중요한 점 | 구현 |
| --- | --- | --- |
| 원문 보존 | 원본 바이트와 문자 위치를 연결합니다. 수정하지 않는 구간은 원본 바이트를 복사합니다. | [SourceDocument](src/main/java/io/utililabs/jsm/source/SourceDocument.java) · [SqlLexer](src/main/java/io/utililabs/jsm/sql/SqlLexer.java) |
| 의미 분석 | 값이 정의되고 사용되는 경로를 추적해 함수 입력과 결과 타입을 판단합니다. | [ValueFlow](src/main/java/io/utililabs/jsm/sql/ValueFlow.java) |
| 변경 계획 | 원본과 대상의 방언을 구분하고 문장 안에서 바꿀 위치를 계산합니다. | [Dialect](src/main/java/io/utililabs/jsm/sql/Dialect.java) · [SqlEngine](src/main/java/io/utililabs/jsm/sql/SqlEngine.java) |
| 독립 검증 | 변환 후보를 다시 파싱하고 토큰, 변경 범위, 결과 컬럼과 바인딩을 대조합니다. | [SqlVerifier](src/main/java/io/utililabs/jsm/sql/SqlVerifier.java) |
| 적용과 복구 | 저장한 계획과 현재 파일을 대조하고 백업과 저널을 남겨 파일 단위로 복구합니다. | [PlanVerifier](src/main/java/io/utililabs/jsm/api/PlanVerifier.java) · [WriteTransaction](src/main/java/io/utililabs/jsm/api/WriteTransaction.java) |

</details>

[프레임워크별 처리](doc/USER-GUIDE.md#프레임워크별-처리) · [SQL 변환 규칙](doc/USER-GUIDE.md#sql-변환-규칙) · [파일과 데이터 보호](doc/USER-GUIDE.md#파일과-데이터-보호)

## 지원 데이터베이스

**6종 DB 간 전체 30방향**을 지원합니다. Oracle · PostgreSQL · MySQL · MariaDB · SQL Server · Tibero

<details>
<summary>변환 방향 표와 적용 조건</summary>

행은 원본 DB, 열은 대상 DB입니다.

| 원본 ↓ / 대상 → | Oracle | PostgreSQL | MySQL | MariaDB | SQL Server | Tibero |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Oracle | — | ✓ | ✓ | ✓ | ✓ | ✓ |
| PostgreSQL | ✓ | — | ✓ | ✓ | ✓ | ✓ |
| MySQL | ✓ | ✓ | — | ✓ | ✓ | ✓ |
| MariaDB | ✓ | ✓ | ✓ | — | ✓ | ✓ |
| SQL Server | ✓ | ✓ | ✓ | ✓ | — | ✓ |
| Tibero | ✓ | ✓ | ✓ | ✓ | ✓ | — |

기존 파일에 직접 적용하려면 Windows 로컬 NTFS 또는 안전한 원자적 교체를 지원하는 Linux 경로를 사용하세요. JSM은 SQL을 정적으로 검증합니다. 실제 DB에서의 실행 결과는 운영 반영 전에 별도로 확인하세요.

</details>

## 기능별 바로가기

| 원하는 작업 | [상세 사용자 가이드](doc/USER-GUIDE.md) |
| --- | --- |
| 변환 대상 고르기 | [파일 하나](doc/USER-GUIDE.md#sql-파일-하나만-바꾸기) · [여러 경로와 DB 지정](doc/USER-GUIDE.md#여러-폴더와-파일-지정하기) · [파일 제외와 인코딩](doc/USER-GUIDE.md#파일-선택과-인코딩) |
| 옵션과 설정 찾기 | [변환 옵션과 기본값](doc/USER-GUIDE.md#변환-옵션과-기본값) · [설정 파일 재사용](doc/USER-GUIDE.md#설정-파일로-반복-실행하기) · [Java API](doc/USER-GUIDE.md#6-java-api) |
| 결과 확인과 문제 해결 | [보고서 읽기](doc/USER-GUIDE.md#8-보고서-판정-및-종료코드) · [복구](doc/USER-GUIDE.md#원본으로-되돌리기) · [오류 해결](doc/USER-GUIDE.md#10-오류-해결) |

<details>
<summary>전체 명령어와 저장한 계획 검증 예제</summary>

Quick Start의 폴더 변환 명령을 전체 옵션 이름으로 쓴 예입니다. 이미 실행했다면 다시 실행할 필요가 없습니다.

```shell
java -jar jsm.jar convert --source "project" --from oracle --to postgresql --apply
```

이미 저장한 계획만 다시 검증하려면 실제 계획 경로를 넣고 다음 두 표현 중 하나만 사용하세요. 원본에 바로 적용할 때는 생략합니다.

```shell
java -jar jsm.jar v -p .jsm/migration/plan.json
```

전체 이름으로 실행하려면 아래 한 줄을 사용하세요.

```shell
java -jar jsm.jar verify --plan .jsm/migration/plan.json
```

</details>

## 보안 및 기여

오류 제보와 기능 제안은 [Issues](https://github.com/UtiliLabs/java-sql-migration-kit/issues)를 이용해 주세요. 개인정보, 인증정보, 회사 소스 또는 실제 업무 쿼리를 공개 이슈에 포함하지 마세요. 보안 취약점은 저장소의 비공개 보안 제보 기능 및 보안 정책을 이용해 주세요.

## 라이선스

Apache License 2.0. 배포물의 LICENSE 및 제3자 고지사항을 확인하세요.

---

<div align="center">

**[UtiliLabs](https://github.com/UtiliLabs)**

*Useful by design. Open by nature.*

</div>
