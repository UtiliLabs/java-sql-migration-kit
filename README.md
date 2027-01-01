# Java SQL Migration Kit (JSM)

**폴더나 파일을 지정해 SQL을 다른 DB 문법으로 변환합니다.** DB 연결 없이 SQL 파일, Java 코드, MyBatis·iBATIS XML을 분석합니다.

[실행 JAR 받기](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest) · **[사용자 가이드](doc/USER-GUIDE.md)** · [상황별 명령 복사](doc/USER-GUIDE.md#상황별-명령-복사하기) · [명령어와 옵션](doc/USER-GUIDE.md#4-cli-명령)

## Quick Start

**Oracle → PostgreSQL** · Java 8 이상 · [설치 방법](doc/USER-GUIDE.md#설치-및-무결성-확인)

`project`를 작업할 폴더나 SQL 파일 경로로 바꾸고 한 줄만 실행하세요.

```shell
java -jar jsm.jar c -s "project" -f oracle -t postgresql -A
```

> **`-A`는 원본을 직접 수정합니다.** 미리 보려면 빼세요. 검토할 SQL이 있으면 기본적으로 전체 적용을 보류합니다.

폴더는 하위 파일까지, 파일은 지정한 하나만 처리합니다. `APPLIED`가 표시되면 `git diff`로 변경 내용을 확인하세요. [보고서](doc/USER-GUIDE.md#실행-결과-확인)는 `.jsm/runs/<실행 ID>/report.html`에 저장됩니다.

## 기능별 바로가기

| 원하는 작업 | [상세 사용자 가이드](doc/USER-GUIDE.md) |
| --- | --- |
| 변환 대상 고르기 | [파일 하나](doc/USER-GUIDE.md#sql-파일-하나만-바꾸기) · [여러 경로와 DB 지정](doc/USER-GUIDE.md#여러-폴더와-파일-지정하기) · [파일 제외와 인코딩](doc/USER-GUIDE.md#파일-선택과-인코딩) |
| 옵션과 설정 찾기 | [변환 옵션과 기본값](doc/USER-GUIDE.md#변환-옵션과-기본값) · [설정 파일 재사용](doc/USER-GUIDE.md#설정-파일로-반복-실행하기) · [Java API](doc/USER-GUIDE.md#6-java-api) |
| 결과 확인과 문제 해결 | [보고서 읽기](doc/USER-GUIDE.md#8-보고서-판정-및-종료코드) · [복구](doc/USER-GUIDE.md#원본으로-되돌리기) · [오류 해결](doc/USER-GUIDE.md#10-오류-해결) |

<details>
<summary>전체 명령어와 저장한 계획 검증 예제</summary>

맨 위의 폴더 변환 명령을 길게 쓴 예입니다. 이미 실행했다면 다시 실행할 필요가 없습니다.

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

## 어떤 부분이 바뀌나요?

Oracle의 숫자 변환식을 PostgreSQL로 바꾸는 예입니다. 주석, 소수 자릿수, 결과 컬럼 이름은 유지합니다.

```diff
 -- 적용 요율
-SELECT CAST(12.50 AS NUMBER(9,2)) AS "Rate" FROM SYS.DUAL;
+SELECT CAST(12.50 AS NUMERIC(9,2)) AS "Rate";
```

JSM은 함수의 반환 타입, 파라미터 순서, 동적 SQL 분기를 분석해 변경할 구간을 정합니다. 의미를 확인할 정보가 부족하면 원문을 보존하고 보고서에 검토 사유를 남깁니다.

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

## 아키텍처

[프레임워크별 처리](doc/USER-GUIDE.md#프레임워크별-처리) · [SQL 변환 규칙](doc/USER-GUIDE.md#sql-변환-규칙) · [파일과 데이터 보호](doc/USER-GUIDE.md#파일과-데이터-보호)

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
