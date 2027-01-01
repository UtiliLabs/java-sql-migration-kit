# Java SQL Migration Kit (JSM)

폴더나 파일을 지정하면 SQL, Java 소스, MyBatis·iBATIS XML에서 쿼리를 찾아 다른 DB 문법으로 변환합니다. DB에 접속하지 않고 로컬에서 실행합니다.

**[전체 사용자 가이드](doc/USER-GUIDE.md)** · [명령어 목록](doc/USER-GUIDE.md#4-cli-명령) · [변환 옵션과 기본값](doc/USER-GUIDE.md#변환-옵션과-기본값) · [기능별 바로가기](#기능별-바로가기)

## Quick Start

[실행 JAR 받기](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest) · [설치 및 무결성 확인](doc/USER-GUIDE.md#설치-및-무결성-확인) · Java 8 이상

받은 JAR의 이름을 `jsm.jar`로 바꾸고 그 폴더에서 PowerShell 또는 Linux 터미널을 여세요.

### 폴더 전체를 Oracle에서 PostgreSQL로 바꾸기

`project`를 작업할 폴더 경로로 바꾸고 **아래 한 줄만 실행하세요.** 하위 폴더까지 찾아 검증된 변경을 **원본 파일에 직접 반영**합니다.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -A
```

**SQL 파일 하나만 바꾸려면** 위 명령의 `"project"` 자리에 `"project/orders.sql"`을 넣으세요. 주변 파일은 건드리지 않습니다.

<details>
<summary>파일 하나만 변환하는 명령 복사하기</summary>

```shell
java -jar jsm.jar c -s "project/orders.sql" -f oracle -t postgresql -A
```

</details>

`-A`를 빼면 원본을 수정하지 않고 결과를 미리 볼 수 있습니다. 검토가 필요한 SQL이 있으면 기본적으로 전체 적용을 보류합니다.

터미널에서 변환 옵션을 확인하려면 `java -jar jsm.jar c -h`를 사용하세요. [옵션 설명과 기본값 보기](doc/USER-GUIDE.md#변환-옵션과-기본값)

### 결과 확인

- **변경 파일**은 원래 경로에 있습니다. 마지막 상태가 `APPLIED`이면 적용된 파일 수와 `git diff`를 확인하세요.
- **보고서**는 실행 위치의 `.jsm/runs/<실행 ID>/report.html`을 여세요. 같은 폴더에 Excel·JSON 보고서와 실제 적용 내역(`application-*.json`)이 저장됩니다.
- **복구**가 필요하면 실행 결과의 `journal` 경로를 사용하세요. [적용 및 복구 방법](doc/USER-GUIDE.md#9-적용-및-복구)

## 기능별 바로가기

| 하려는 작업 | 사용자 가이드 |
| --- | --- |
| 명령어와 옵션 찾기 | [명령어별 용도](doc/USER-GUIDE.md#4-cli-명령) · [단축어 표](doc/USER-GUIDE.md#명령어와-옵션-단축어) · [변환 옵션과 기본값](doc/USER-GUIDE.md#변환-옵션과-기본값) |
| 특정 파일만 선택하거나 폴더 제외하기 | [작업 경로 지정](#다른-db나-경로를-지정하려면) · [확장자·포함·제외 옵션](doc/USER-GUIDE.md#파일-선택과-인코딩) |
| 프로젝트 설정을 저장해 재사용하기 | [YAML 예제](doc/USER-GUIDE.md#파일-탐색부터-보고서까지-설정하는-예제) · [설정 항목](doc/USER-GUIDE.md#설정-항목) |
| Java·MyBatis·iBATIS에서 SQL 찾기 | [파일 및 프로젝트 분석](doc/USER-GUIDE.md#3-파일-및-프로젝트-분석) · [Java API](doc/USER-GUIDE.md#6-java-api) |
| DB별 변환 규칙 설정하기 | [지원 DB와 버전](doc/USER-GUIDE.md#2-지원-db-및-의미-계약) · [테이블·컬럼 매핑](doc/USER-GUIDE.md#스키마테이블컬럼-매핑) · [함수 매핑](doc/USER-GUIDE.md#사용자-정의-함수-매핑) |
| 적용 결과를 확인하거나 되돌리기 | [보고서 읽기](doc/USER-GUIDE.md#우선순위와-변경-검토) · [오류 해결](doc/USER-GUIDE.md#10-오류-해결) · [적용 및 복구](doc/USER-GUIDE.md#9-적용-및-복구) |

## 다른 DB나 경로를 지정하려면

| 바꾸고 싶은 항목 | 예시 |
| --- | --- |
| 작업할 폴더나 파일 | `-s "D:/업무 프로젝트/sql"` 또는 `-s "/home/me/project"` |
| 여러 경로를 한 번에 처리 | `-s "src" -s "common/orders.sql"` |
| 원본 DB | `-f oracle` |
| 대상 DB | `-t postgresql` |

DB 이름은 `oracle`, `postgresql`, `mysql`, `mariadb`, `sqlserver`, `tibero` 중에서 선택하세요.

<details>
<summary>같은 명령을 단축어 없이 보기</summary>

맨 위의 폴더 변환 명령을 길게 쓴 예입니다. 이미 실행했다면 다시 실행할 필요가 없습니다.

```shell
java -jar jsm.jar convert --source "project" --from oracle --to postgresql --apply
```

</details>

<details>
<summary>이전에 저장한 계획만 다시 검증하기</summary>

`-A`로 바로 적용할 때는 이 단계가 필요 없습니다. 저장한 계획이 있으면 아래 경로를 실제 `plan.json` 경로로 바꾸세요.

```shell
java -jar jsm.jar v -p .jsm/migration/plan.json
```

같은 명령을 전체 이름으로 쓰면 다음과 같습니다.

```shell
java -jar jsm.jar verify --plan .jsm/migration/plan.json
```

</details>

## 어떤 부분이 바뀌나요?

Oracle의 숫자 변환식을 PostgreSQL로 바꾸는 예입니다. 주석, 소수 자릿수, 결과 컬럼 이름은 유지합니다.

```diff
 -- 적용 요율
-SELECT CAST(12.50 AS NUMBER(9,2)) AS "Rate" FROM SYS.DUAL;
+SELECT CAST(12.50 AS NUMERIC(9,2)) AS "Rate";
```

JSM은 함수의 반환 타입, 파라미터 순서, 동적 SQL 분기를 분석해 변경할 구간을 정합니다. 의미를 확인할 정보가 부족하면 원문을 보존하고 보고서에 검토 사유를 남깁니다.

## 지원 데이터베이스

**6종 DB 간 전체 30방향**을 지원합니다. 행은 원본 DB, 열은 대상 DB입니다.

| 원본 ↓ / 대상 → | Oracle | PostgreSQL | MySQL | MariaDB | SQL Server | Tibero |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Oracle | — | ✓ | ✓ | ✓ | ✓ | ✓ |
| PostgreSQL | ✓ | — | ✓ | ✓ | ✓ | ✓ |
| MySQL | ✓ | ✓ | — | ✓ | ✓ | ✓ |
| MariaDB | ✓ | ✓ | ✓ | — | ✓ | ✓ |
| SQL Server | ✓ | ✓ | ✓ | ✓ | — | ✓ |
| Tibero | ✓ | ✓ | ✓ | ✓ | ✓ | — |

기존 파일에 직접 적용하려면 Windows 로컬 NTFS 또는 안전한 원자적 교체를 지원하는 Linux 경로를 사용하세요. JSM은 SQL을 정적으로 검증합니다. 실제 DB에서의 실행 결과는 운영 반영 전에 별도로 확인하세요.

## 아키텍처

```mermaid
flowchart LR
    accTitle: Java SQL Migration Kit 아키텍처
    accDescr: 파일 추출기와 DB 프로필이 공통 엔진에 입력을 제공한다. 엔진은 원문 좌표에 의미 모델을 연결해 변환한다. 검증기는 대상 SQL을 재파싱하고 반환 계약을 대조해 변경 계획을 만든다.
    subgraph inputs["입력 어댑터"]
        direction TB
        files("파일별 SQL 추출<br/>SQL · XML · Java")
        profiles("DB별 방언 프로필<br/>원본 DB · 대상 DB")
        files ~~~ profiles
    end

    subgraph engine["공통 SQL 엔진"]
        direction TB
        source("원문 모델 · CST<br/>토큰 · 주석 · 바이트 좌표")
        semantics("의미 분석과 변환 · IR<br/>타입 · 함수 · 바인딩")
        source --> semantics
    end

    subgraph results["검증과 출력"]
        direction TB
        verify("대상 SQL 재검증<br/>재파싱 · 반환 계약 대조")
        patch("변경 계획과 보고서<br/>최소 패치 · 검토 사유")
        verify --> patch
    end

    inputs --> engine --> results
    classDef surface fill:#ffffff,stroke:#a6b5c0,color:#193247;
    classDef model fill:#155666,stroke:#155666,color:#ffffff;
    class files,profiles,verify,patch surface;
    class source,semantics model;
    style inputs fill:#f2f5f8,stroke:#adbac6,color:#193247
    style engine fill:#e3f2f1,stroke:#47858a,color:#103e47
    style results fill:#f2f5f8,stroke:#adbac6,color:#193247
    linkStyle default stroke:#637e89,stroke-width:1.6px;
    linkStyle 0 stroke:transparent,stroke-width:0px;
```

CLI와 Java API는 이 엔진을 함께 사용합니다. 30개 방향마다 원본과 대상의 프로필을 각각 선택하고, 스키마와 함수 계약을 대조합니다. 검증을 통과한 변경은 원문 좌표에 연결되므로 Git diff에서 실제 수정 구간을 확인할 수 있습니다. [상세 아키텍처와 보안](doc/USER-GUIDE.md#11-아키텍처와-보안)

## 보안 및 기여

오류 제보와 기능 제안은 [Issues](https://github.com/UtiliLabs/java-sql-migration-kit/issues)를 이용해 주세요. 개인정보, 인증정보, 회사 소스 또는 실제 업무 쿼리를 공개 이슈에 포함하지 마세요. 보안 취약점은 저장소의 비공개 보안 제보 기능 및 보안 정책을 이용해 주세요.

## 라이선스

Apache License 2.0. 배포물의 LICENSE 및 제3자 고지사항을 확인하세요.

---

<div align="center">

**[UtiliLabs](https://github.com/UtiliLabs)**

*Useful by design. Open by nature.*

</div>
