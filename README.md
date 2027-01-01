<div align="center">

# Java SQL Migration Kit (JSM)

**DB 전환을 위한 의미 기반 SQL 마이그레이션 도구**

*Preserve the meaning. Migrate the SQL. Keep your application.*

Oracle · PostgreSQL · MySQL · MariaDB · SQL Server · Tibero

**Java 8+ · UTF-8 · Standalone JAR · Apache 2.0**

[제품 소개](#제품-소개) · [주요 기능](#주요-기능) · [Quick Start](#quick-start) · [아키텍처](#아키텍처) · [안전한 적용](#안전한-적용과-복구) · [상세 가이드](doc/USER-GUIDE.md)

</div>

---

## 제품 소개

Java SQL Migration Kit(JSM)는 기존 업무 시스템의 데이터베이스를 다른 DB로 전환할 때 애플리케이션에 포함된 SQL을 찾아 분석하고, 원래 업무 결과를 유지하는 방향으로 변환하는 오픈소스 도구입니다.

JSM은 로컬 파일만으로 동작합니다. SQL 파일 하나만 지정해도 되며 DB 연결 정보와 드라이버는 필요 없습니다. Java 소스가 있으면 JDBC 호출을 정적으로 읽어 파라미터와 반환 타입을 대조합니다. 업무 SQL을 실행하거나 데이터를 이전하지 않습니다.

DB를 변경하면 단순히 `NVL`을 `COALESCE`로 변경하는 것만으로는 해결되지 않습니다. 문자열의 선행 0이나 후행 공백이 사라지거나 날짜에 시·분·초가 추가되고, 소수 초 정밀도가 달라지거나 Java에서 읽는 컬럼 이름과 타입이 바뀌어 기존 기능이 정상적으로 동작하지 않을 수 있습니다.

또한 실제 업무 프로젝트의 쿼리는 여러 모듈의 MyBatis XML, Java 문자열, 독립 SQL 파일, 사용자 정의 쿼리 파일에 흩어져 있습니다. 주석, 동적 조건, 파라미터 바인딩, 공통 SQL 참조도 그대로 유지해야 합니다.

JSM은 이러한 문제를 프로젝트 단위로 다룹니다. 사용자는 프로젝트 루트 또는 특정 폴더와 원본·대상 DB를 지정하고, 하위 파일의 SQL을 일괄 분석·변환한 뒤 기존 Git으로 변경 내용을 확인할 수 있습니다.

**SQL의 문법만 바꾸는 것이 아니라 원래 의미와 애플리케이션 계약을 유지하는 것이 핵심입니다.**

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

## 이런 상황에 사용합니다

| 상황 | 활용 방법 |
| --- | --- |
| 6종 DB 사이의 전환 | 원본과 대상의 버전·함수·타입·NULL·페이징 차이를 해당 방향에서 검토 |
| 다수 모듈 및 레거시 시스템 | 쿼리 파일 자동 발견, 매퍼/공통 SQL 관계 분석, 일괄 변환 |
| DB 전환 사전 검토 | 자동 변환 가능·검토 필요·미지원 항목과 수정 위치 파악 |
| 변환 후 회귀 검증 | 저장 계획·원문·후보의 반환 및 바인딩 계약 재검증 |

## 주요 기능

| 기능 | 설명 |
| --- | --- |
| 6종 DB 상호 변환 | Oracle, PostgreSQL, MySQL, MariaDB, SQL Server, Tibero 간 전체 30방향의 의미 기반 변환 |
| 의미 기반 SQL 분석 | Java와 매퍼의 입력부터 SQL 분기·함수·반환값·저장 범위까지 값 흐름 추적 |
| 사용자 정의 함수 매핑 | 스키마와 패키지, 인자 순서, 생략한 기본값, NULL 처리 및 반환 계약을 대조하고 필요한 이름만 변경 |
| 난수와 식별자 생성 | 시드·세션 상태와 평가 횟수가 결과에 영향을 주는 호출을 구분하고 [검토 방법](doc/USER-GUIDE.md#난수와-식별자-생성)을 안내 |
| 생성 키 검증 | 시퀀스 값 발급과 현재값 조회를 구분하고 MyBatis의 DB별 `selectKey` 선택과 본문 바인딩을 함께 확인 |
| 프로젝트 일괄 처리 | 지정 루트 및 하위 폴더 자동 재귀 탐색, `source.profiles[].root` 기준 모듈별 평가 및 합계 |
| 프레임워크 독립 | Spring Boot 등 프레임워크 설치 또는 대상 프로젝트 빌드 없이 정적 분석 |
| 동적 SQL | MyBatis·iBATIS 조건·반복·공통 SQL 및 매퍼 구조 보존 |
| 쿼리 파일 확장자 | 기본 포맷 및 사용자 지정 확장자/추출 규칙 |
| Java 내장 SQL 및 JPA | JDBC, Native SQL 등 정적 추출; JPQL/HQL/ORM DB 종속성 진단 |
| 프로시저 | [호출 계약](doc/USER-GUIDE.md)에 따라 JDBC·MyBatis 호출과 SQL 파일의 직접 호출을 구분하고 인자 순서·기본값·NULL·날짜 범위와 매핑을 대조 |
| 반환 계약 보존 | 날짜·시간·초 정밀도, 문자열 길이와 공백, 빈 문자열과 NULL의 구분, 숫자 정밀도, 분기별 바인딩 값과 결과 컬럼의 이름·JDBC 타입 분석 |
| SQL 스크립트 실행 계약 | 트랜잭션·세이브포인트와 클라이언트별 실행 횟수를 분석하고 독립 조회의 제출 명령을 대상 문장 구분자로 변환 |
| 원본 보존 | 필요한 SQL 구간만 수정하고 주석 본문·바인딩·포맷·인코딩과 주변 소스를 보존 |
| 안전한 적용 | 미리보기, 동일 경로 파일 교체, 변경 충돌 감지, 백업 및 복구 |
| 오프라인 계획 검증 | 같은 입력과 설정으로 변경 계획을 재현하여 원본·후보·참조·해시를 확인 |
| 마이그레이션 보고서 | HTML·Excel·JSON의 원문 좌표, 변환 근거, 위험, 수동 조치, 검증 결과 |

### 왜 의미 기반 분석이 필요한가?

아래는 원본이 문자열을 반환하는 경우의 예입니다.

| 원본 반환 계약 | 피해야 할 변경 |
| --- | --- |
| `2026-12-04` | `2026-12-04 00:00:00` |
| `2026-12-04 05:49:07` | `2026-12-04 05:49:07.000` |
| `05:49:07.123` | `05:49:07.123000` |
| `00001234` | `1234` |
| `1000.00` | `1000` |
| 후행 공백이 포함된 `ABC   ` | `ABC` |
| SQL NULL | 빈 문자열 |

원본 반환값이 숫자나 날짜 객체인 경우에는 문자열로 강제 변환하지 않습니다. 타입과 정밀도도 원래 계약의 일부입니다. 대상 DB의 최대 정밀도 등 물리적 한계로 의미 보존이 불가능하면 이를 알려주고 원본을 유지합니다.

### 개발자가 작성한 SQL을 그대로 존중합니다

```sql
-- NVL 과거 코드: 이 주석은 변경하지 않습니다.
select /* 고객 정보 조회 */ nvl(customer_name, '미등록') as "CustomerName"
  from Customer
 where customer_id = :customerId;
```

설정값이나 사용자 정의 블록에 독립적인 조회문이 여러 개 있으면 문장별 ID와 원본 파일 위치로 변경을 확인할 수 있습니다.
같은 파일에서 여러 쿼리가 공통 조각을 참조하면 [사용자 가이드](doc/USER-GUIDE.md)의 `include-delimiter`와 `fragment-ids`를 함께 지정하세요. 모든 호출에서 일치하는 변경만 조각 원문에 한 번 반영합니다.

실제 함수가 변환 가능한 경우 필요한 SQL 구간만 수정합니다. `--` 및 블록 주석, 문자열 안의 SQL처럼 보이는 내용, 인용 별칭의 대소문자, 파라미터명과 바인딩 순서는 독립적으로 분석합니다.

파일을 단순히 세미콜론이나 줄 단위로 자르지 않고 SQL 문장, 매퍼 ID, 배치, 동적 SQL 및 공유 조각을 구별합니다. 여러 MyBatis 또는 iBATIS XML에서 같은 조각을 호출하면 모든 호출의 변경이 일치하고 검증된 경우에만 선언 파일에서 한 번 수정합니다. SQL Server의 연속 조회는 각 문장과 대상 경계를 검증한 뒤 필요한 세미콜론만 추가합니다. DB별 힌트와 실행형 주석은 별도로 판단합니다. 중첩 주석의 끝이 달라지는 경우에는 행 끝과 본문을 보존할 수 있을 때만 구분자를 바꿉니다.

## 지원 데이터베이스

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

SQL의 실제 동작은 DB 버전, 세션 설정, 스키마, 드라이버, 데이터 및 실행 문맥에 따라 다릅니다. 역슬래시가 포함된 문자열과 MySQL·MariaDB의 큰따옴표 및 `||` 연산자는 [문자열과 바인딩 경계](doc/USER-GUIDE.md#문자열과-바인딩-경계)에서 세션별 설정 방법을 확인하세요. 기준 버전과 기능군별 의미 제약은 [사용자 가이드](doc/USER-GUIDE.md) 및 `dialects` 명령에서 확인합니다.

```text
java -jar jsm.jar ls -F json
java -jar jsm.jar dialects --from oracle --to postgresql --format json
java -jar jsm.jar e -r function.first-non-null
java -jar jsm.jar ls -f mysql --from-version 8.0.31 -t postgresql --to-version 16 -F json
```

## 분석 대상 및 파일 형식

프로젝트 하위의 확장자 없는 파일과 사내 확장자도 내용으로 탐색합니다. `--extensions sql,xml`은 대상을 제한하고 `--add-extensions custom`은 목록에 추가합니다. 점 없이 입력하며 대소문자를 구분하지 않습니다. Java 메서드의 인자와 지역 문자열, 매퍼 본문, 설정값에 포함된 SQL을 찾습니다. 사내 확장자의 JSON·YAML·properties에서 발견한 SQL을 변경하려면 [설정 가이드](doc/USER-GUIDE.md)에 따라 파일 형식과 키 경로를 지정하세요. 실행 문맥이나 경계가 불분명한 후보는 보고서의 파일·행·열에서 검토할 수 있습니다.

문자열 입력은 가능한 값과 길이 범위를 구분합니다. 길이만 확인한 입력은 날짜나 숫자의 포맷으로 추정하지 않습니다.

Java에서 포맷한 날짜가 지역 Map을 거쳐 MyBatis 날짜 함수에 전달되면, 보고서의 **파라미터 값 흐름**에서 값을 만든 Java 행과 값을 읽는 매퍼 행을 함께 볼 수 있습니다. 예를 들어 Java가 주 기준 연도를 만들고 SQL이 달력 연도를 기대하면 `FORMAT_YEAR_BASIS_REVIEW`가 연말·연초에 확인할 호출을 가리킵니다.

생성자가 값을 그대로 저장하고 getter가 반환하는 DTO도 매퍼 바인딩과 연결합니다. 생성자와 매퍼 메서드의 오버로드를 구분할 때는 다른 파일에 선언된 상위 클래스와 구현 인터페이스도 함께 확인합니다. `SqlSession.getMapper()` 호출에서는 확인된 매퍼 인터페이스의 `@Param` 이름을 XML 및 애너테이션 SQL의 바인딩에 연결합니다. DTO와 매퍼 인터페이스 선언을 참조 전용 경로로 제공할 수 있습니다. 재분석할 파일은 `-s`로, 함께 읽을 호출자나 공통 SQL은 `-r`로 지정합니다. HTML·XLSX의 **참조 관계**에서 변경이 닿는 읽기 전용 호출자와 변경에 사용된 공통 선언을 확인하세요.

MyBatis 매퍼가 다른 폴더의 공통 SQL을 참조하면 선언과 소비 쿼리를 함께 분석합니다. `databaseIdProvider` 별칭 변경이 필요한 설정과 연결 매퍼는 하나의 의존 그룹으로 보호합니다. 대상 방언 검증에서는 같은 키워드도 위치에 따라 구분합니다. 예를 들어 MySQL에서 Oracle 19c로 옮길 때 테이블 별칭의 `AS`만 제거하고 컬럼 별칭의 `AS`와 주변 업무 주석을 보존합니다.

한 프로젝트에서 여러 원본 DB를 사용한다면 `source.profiles`로 모듈·파일별 프로필과 매퍼 namespace·쿼리 ID별 예외를 지정합니다. 사용자 정의 `blocks` 파일에서는 `query-id`로 블록마다 원본 DB를 선택할 수 있습니다. 같은 프로젝트 범위에서 각각의 SQL을 해당 원본 방언으로 분석합니다.

사용자 정의 XML은 [상세 가이드](doc/USER-GUIDE.md)의 `format: xml`과 `key-paths`로 본문과 속성을 선택합니다. `queries.entry.@sql`은 해당 요소의 `sql` 속성만 선택합니다.

MyBatis에 같은 `#{item.id}`가 여러 번 나오면 각 사용 위치의 순번을 유지합니다. JDBC 타입과 실제 정수 바인딩 방식을 확인할 수 있는 매퍼에서는 SQL 변경을 계획한 뒤 대상 SQL과 파라미터 목록을 다시 대조합니다.

iBATIS 매퍼도 조건별 SQL과 바인딩 순서를 대조합니다. `iterate`는 호출자가 보장하는 최대 크기까지 분석하며, iBATIS의 개행 처리로 한 줄 주석이 다음 SQL을 포함하면 해당 구간을 검토 대상으로 표시합니다. [매퍼 입력 계약](doc/USER-GUIDE.md#매퍼-반복-바인딩)

| 대상 | 처리 방향 |
| --- | --- |
| `.sql` | 여러 SQL 문장, 배치 및 스크립트 구분자 분석 |
| `.xml` | MyBatis, iBATIS, JPA query 정의 및 사용자 정의 XML |
| `.java` | Java 21까지의 표준 소스 문법에서 JDBC, Spring JDBC, MyBatis 애너테이션·`<script>`·정적 SQL 공급자, JPA Native SQL 등 정적으로 식별 가능한 내장 SQL |
| `.qry`, `.query` | 일반 SQL 또는 사용자 정의 쿼리 포맷 |
| `.jpql`, `.hql` | 객체 쿼리 언어 구분 및 DB 종속 구문 진단 |
| `.properties`, `.yaml`, `.yml`, `.json` | 구조적 경로에 포함된 SQL |
| 사용자 정의 확장자 | 파일 포맷 및 추출 규칙 지정 |

JSM 실행에는 Spring Boot, MyBatis, JPA 같은 프레임워크 설치가 필요하지 않습니다. Java 소스 없이 SQL 및 XML 파일만 제공해도 독립 분석이 가능합니다. Java 소스가 있는 경우 추가 반환 타입 및 SQL 소비 문맥을 분석할 수 있습니다.

JPA의 Native SQL은 SQL 변환 대상으로, JPQL 및 ORM이 생성하는 쿼리는 별도 언어·호환성 분석 대상으로 처리합니다. 임의의 런타임 동적 SQL을 정적 분석으로 완전히 복원할 수는 없습니다.

## Quick Start

### 1. 실행 환경

- Java 8 이상에서 실행합니다.
- 독립 실행형 JAR(`java-sql-migration-kit-<version>.jar`)을 사용합니다. 아래 예제에서는 다운로드한 JAR를 `jsm.jar`로 복사하거나 이름을 바꿔 실행합니다. 기본 인코딩은 UTF-8입니다.
- 분석·변환·검증에는 DB 연결, 대상 프로젝트 빌드, 별도 서버 및 인터넷 연결이 필요하지 않습니다.
- JSM의 분석·변환·검증은 로컬에서 실행됩니다. 필요에 따라 DDL 또는 스키마 JSON을 제공합니다.

[최신 릴리즈](https://github.com/UtiliLabs/java-sql-migration-kit/releases/latest)에서 버전이 표시된 JAR와 `SHA256SUMS.txt`를 같은 폴더에 받으세요. [무결성 확인 및 설치](doc/USER-GUIDE.md#설치-및-무결성-확인) 후 시작합니다.

### 한 번에 변환하고 원본에 적용하기

`project` 폴더와 하위 폴더를 대상으로 다음 두 명령 중 **하나만** 실행하세요. `-A`는 `--apply`의 단축어입니다.

```shell
java -jar jsm.jar c -s project -f oracle -t postgresql -A
java -jar jsm.jar convert --source project --from oracle --to postgresql --apply
```

JSM이 계획 생성과 검증을 거쳐 변경이 필요한 원본 파일만 수정합니다. 별도로 `verify`나 `apply`를 실행할 필요가 없습니다. `-A`를 생략하면 기본값은 미리보기입니다. 검토가 필요한 항목이 있으면 기본적으로 전체 적용을 차단합니다.

**실제 반영 여부는 마지막 적용 상태와 변경 파일 수로 확인하세요.** 진행률 100%는 해당 단계의 처리가 끝났다는 뜻입니다. `APPLIED`는 원본에 반영됐다는 뜻입니다. Windows 로컬 NTFS와 Linux의 안전한 원자적 교체를 지원하는 경로에서 원본을 바로 수정합니다. 파일을 옮길 필요 없이 `git diff`로 변경 내용을 확인하세요. `ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE`이면 적용 상태와 복구 기록을 확인하세요.

보고서는 실행한 위치의 `.jsm/runs/<실행 ID>/`에 따로 저장됩니다. `report.html`, `report.xlsx`, `report.json`은 분석 결과이며, `plan.json`은 변환 계획입니다. 실제 적용 결과는 `application-*.json`을 확인하세요.

[새 폴더로 내보내기](doc/USER-GUIDE.md#새-폴더로-내보내기) · [적용과 복구](#안전한-적용과-복구)

### 2. 원본을 유지하고 먼저 살펴보기

배포 JAR를 `jsm.jar`로 저장한 폴더에서 다음 예제를 실행합니다. PowerShell과 Linux 셸 모두 같은 명령을 사용할 수 있습니다.

```shell
java -jar jsm.jar -h
java -jar jsm.jar c -h
java -jar jsm.jar ls
```

다음 두 명령은 현재 폴더를 대상으로 같은 변환 계획을 생성합니다. 각 실행은 별도 결과 폴더를 사용합니다.

```shell
java -jar jsm.jar c -s . -f oracle -t postgresql
java -jar jsm.jar convert --source . --from oracle --to postgresql --dry-run
```

```powershell
java -jar jsm.jar convert --source "C:\dev\my-project" --from oracle --to postgresql --dry-run --output .jsm/migration
```

여러 폴더나 파일을 함께 분석하려면 경로마다 `-s`를 반복합니다. 폴더는 하위까지 탐색하고 개별 파일은 지정한 파일만 읽습니다. 하위 폴더를 추가로 지정해도 상위 경로의 명시적 제외 규칙과 JSM 백업 보호는 유지됩니다. 아래 예제는 프로젝트 루트에서 같은 범위를 지정합니다.

```shell
java -jar jsm.jar c -s src -s README.md -f oracle -t postgresql
java -jar jsm.jar convert --source src --source README.md --from oracle --to postgresql --verbose
```

진행 표시는 탐색·분석·결과 정리 순으로 갱신됩니다. 파일 대조 결과에는 SQL 포함, 의심, SQL 없음, 참조·설정, 바이너리, 실패가 각각 몇 파일인지 표시됩니다. SQL이 여러 개인 파일도 한 번만 셉니다. 파일과 SQL의 총수가 각각 확정되면 완료 비율을 따로 표시합니다. SQL 경계가 불분명하면 전체 SQL 수는 `?`로 남습니다. 변환 계획·변경 불필요·검토·실패 건수와 시간을 함께 확인하세요. 파일 분석에서 `-F json`을 쓰면 결과 JSON은 표준 출력으로, 진행 상황과 종료 코드·보고서 폴더는 표준 오류로 전달됩니다. `-q`는 진행 표시와 일반 요약을 숨깁니다. `java -jar jsm.jar c --no-color -h`로 ANSI 색상 없이 도움말을 확인하세요.

### 3. 특정 폴더와 확장자만 변환

```powershell
java -jar jsm.jar convert --source "C:\dev\my-project\mapper" --from oracle --to mysql --extensions xml,sql,qry --dry-run --output .jsm/mapper
```

파일은 일일이 지정할 필요가 없습니다. 특수 파일의 내부 쿼리 구분 방식은 필요에 따라 YAML로 지정할 수 있습니다.

### 4. 저장한 계획 재검증

```sh
java -jar jsm.jar v -p .jsm/migration/plan.json
java -jar jsm.jar verify --plan .jsm/migration/plan.json --config migration.yml
```

계획을 만들 때 별도 YAML 설정을 사용한 경우 같은 파일을 전달합니다. 원본·참조·로컬 스키마와 후보 변경 범위를 다시 대조합니다. 정적 검증이 통과하면 `scope: STATIC`과 종료코드 0을 반환합니다. 같은 계획에 기록된 기존 불일치는 적용을 차단합니다. `REPLAY_DOCUMENT_LIMIT`이 표시되면 공통 SQL과 호출 관계를 유지한 채 독립된 범위로 나누어 계획을 다시 생성하세요.

### 5. 검토한 변환 계획 적용

```bash
java -jar jsm.jar ap -p .jsm/migration/plan.json
```

`java -jar jsm.jar d -s .`로 원본 교체 환경을 먼저 확인하세요. `ATOMIC_SOURCE_REPLACEMENT_UNAVAILABLE`이 표시되면 `java -jar jsm.jar ap -p .jsm/migration/plan.json -o ../migrated-jsm`처럼 새 폴더에 변경 파일을 내보낼 수 있습니다.

적용은 파일 경로와 이름을 유지하고 검증된 구간만 교체합니다. 기본적으로 검토 항목이 있으면 일괄 쓰기를 차단합니다. 파일시스템이 안전한 원자적 교체와 원본 수정 시각의 정밀도 보존을 지원해야 하며 결과의 `journal` 필드에서 복구 기록 위치를 확인할 수 있습니다. CLI는 계획 폴더에 검증(`verification-*.json`), 적용·내보내기(`application-*.json`), 복구(`recovery-*.json`) 결과를 실행별로 저장합니다.

### 6. 기존 Git으로 확인

```powershell
git diff --stat
git diff
```

스테이징된 변경은 `git diff --cached`로 따로 확인합니다. 기본 적용은 대상 파일의 기존 변경을 보호합니다. `--allow-dirty`를 선택해도 스테이징과 미스테이징 변경 중 하나라도 적용 행과 겹치면 해당 작업을 차단합니다. JSM은 Git 인덱스를 수정하거나 자동으로 Commit·Push하지 않습니다.

### 7. 변경 복구 및 도움말

```powershell
java -jar jsm.jar doctor --source "C:\dev\my-project"
java -jar jsm.jar dialects
java -jar jsm.jar --help
```

`rec -j` 뒤에 적용 결과의 `journal` 경로를 지정하면 이번 작업의 백업과 현재 파일을 대조해 복구합니다. 이후에 수정된 파일은 복구 충돌로 보고합니다.

> 명시적 `--output`을 생략하면 `.jsm/runs/<run-id>`에 작업 결과가 생성됩니다. CLI에 표시되는 실제 plan 경로를 사용하세요. 계획을 YAML 설정과 함께 생성했다면 `verify`에도 같은 설정을 전달하세요.

## 사용 예시 — MyBatis XML

Oracle 원본 예시:

```xml
<select id="findCustomer" resultType="map">
    SELECT CUSTOMER_ID,
           TO_CHAR(CREATED_DT, 'YYYY-MM-DD HH24:MI:SS') AS "createdDate"
      FROM CUSTOMER
    <where>
        <if test="customerId != null">
            CUSTOMER_ID = #{customerId}
        </if>
    </where>
</select>
```

MySQL 변환 후보 예시:

```xml
<select id="findCustomer" resultType="map">
    SELECT CUSTOMER_ID,
           DATE_FORMAT(CREATED_DT, '%Y-%m-%d %H:%i:%s') AS `createdDate`
      FROM CUSTOMER
    <where>
        <if test="customerId != null">
            CUSTOMER_ID = #{customerId}
        </if>
    </where>
</select>
```

위 예시는 날짜·시간의 원본 타입 및 세션 시간대, 지원 DB 버전, 데이터 범위, NULL 처리, 결과 label 등 의미 전제가 확인된 경우의 변환 후보입니다. 이 예시의 적용 여부는 실제 입력의 전제에 따라 달라집니다.

`id`, `resultType`, 동적 태그, 조건식, 바인딩 이름 및 순서는 유지합니다. 날짜 문자열 형식의 초 단위까지 보존하는 의미 규칙을 적용합니다.

## 선택 YAML 설정

```yaml
source:
  path: C:/dev/my-project
  add-extensions: [qry, query]
  exclude: ['**/vendor/**']
  encoding: UTF-8
  formats:
    - glob: '**/*.qry'
      format: sql
    - glob: '**/queries.properties'
      format: properties
      key-paths: ['queries.*']
migration:
  from: oracle
  to: postgresql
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
  directory: .jsm/configured
  formats: [html, xlsx, json]
  include-sql-text: false
```

기본 사용에서는 YAML이 필수는 아닙니다. DB 버전, 스키마, 추가 추출 포맷, 반환 계약 및 연결 설정 등 복잡한 요구에 맞춰 사용합니다. 전체 설정과 기본값은 [사용자 가이드](doc/USER-GUIDE.md)에서 확인합니다.

대상 DB의 스키마·테이블·컬럼 이름이 다르면 실제 식별자를 설정하고 기존 반환 컬럼명을 유지할 수 있습니다. [스키마·테이블·컬럼 매핑 예제](doc/USER-GUIDE.md#스키마테이블컬럼-매핑)

## 사용자 편의 기능

| 기능 | 사용 방법 |
| --- | --- |
| 환경 사전 점검 | `d` / `doctor` — JDK, 설정, 경로 접근과 작업·참조 범위 충돌 확인 |
| 방언 및 규칙 조회 | `ls` / `dialects`, `e -r <id>` / `explain --rule <id>` |
| 기본 설정 조회 | `java -jar jsm.jar analyze -G` |
| YAML과 CLI를 합친 설정 조회 | `java -jar jsm.jar convert --show-config --config migration.yml --threads 2 --format json` |
| 기본 설정 생성 | `i --output migration.yml` / `init-config --output migration.yml` |
| 적용·복구 도움말 | `ap -h` / `apply --help`, `rec -h` / `recover --help` |
| 오프라인 스키마 분석 | 로컬 DDL과 스키마 JSON에서 컬럼 타입·값 범위·키를 확인하고 승인된 함수 계약을 대조 |
| 인코딩 | UTF-8 기본, 파일별 레거시 인코딩 지정 및 원본 유지 |
| IDE 연계 | 보고서의 파일:행:열 위치 및 VS Code Git Diff |
| 단일 SQL/표준입력 | `convert --stdin`으로 읽기 전용 변환 |
| 경로 점검 | `java -jar jsm.jar d -s .` 또는 `java -jar jsm.jar doctor --source . --output ./jsm-check --format json`으로 출력 폴더를 만들지 않고 권한을 확인합니다. |
| CSV 내보내기 | YAML의 `report.formats`를 `[html, xlsx, json, csv]`로 지정하면 `report.csv`에도 변환 계획과 검토 항목을 저장합니다. |
| 반복 마이그레이션 | `cmp -b before/report.json -c after/report.json`으로 비교합니다. 재발 확인에는 `-H earlier/report.json`을 추가합니다. |
| 위험도·작업 분류 | 원본·대상 설정 ID별 반복 진단, 원인별 조치와 의존 그룹 확인 |
| CI/자동화 | JSON 출력과 안정적인 종료코드, 비대화형 실행 |

Java API에서는 파일 변환 결과의 `writePlan`과 검증 결과의 `writeVerification`으로 CLI와 호환되는 UTF-8 JSON을 저장합니다. [상세 사용 가이드](doc/USER-GUIDE.md)에서 CLI·Java API·YAML·보고서·오류 해결·복구 방법을 확인할 수 있습니다.


## 안전한 적용과 복구

| 원칙 | 동작 |
| --- | --- |
| 기본 읽기 전용 | 명시적 적용 전 원본 변경 없음 |
| 1:1 파일 교체 | 원래 경로와 파일명 유지, 필요한 SQL 구간만 변경 |
| 원문 보존 | 주석, 인코딩, BOM, CRLF/LF, SQL 외 구간 보존 |
| 바인딩 보존 | 이름, 순번, 개수 및 동적 조건별 바인딩 계약 확인 |
| 충돌 감지 | 원본 변경, Git 기존 변경, 링크 경로, 중복 적용 확인 |
| 백업·복구 | 이번 변경만 안전하게 복구하고 사용자 변경 보존 |
| 불확실성 표시 | 의미 또는 검증이 불확실한 SQL의 자동 적용 차단 |
| 데이터 보호 | SQL과 연결정보 로컬 처리, 보고서 원문 및 개인정보 기본 비노출 |

Git이 없는 환경에서도 동작하며, 별도의 백업 및 복구 방법을 제공합니다. 기본적으로 운영 DB에 변경 SQL을 자동 실행하지 않습니다.

## 변환 결과 보고서

**이전 우선순위**에서 차단 사유와 의존 그룹을 먼저 확인하세요. **평가 집계**에서는 경로·DB 조합·기능·규칙별 대상을 확인할 수 있습니다. XLSX에서 열 제목으로 필터링하거나 정렬하세요.

변경 줄의 원문까지 비교하려면 `java -jar jsm.jar c -s src -f oracle -t postgresql -D`를 실행하세요. `-D`(`--preview-diff`)는 민감한 내용이 포함될 수 있는 로컬 `preview.patch` 생성에 동의하는 옵션입니다. 이 파일은 외부에 공유하지 마세요.

결과는 소스 수정 범위와 분리된 작업 폴더에 생성됩니다.

- 프로젝트/파일/SQL 단위 발견 및 변환 현황
- 변경된 쿼리 위치, 변환 규칙, 의미 보존 근거 및 위험
- 자동 변환 가능, 검토 필요, 미지원, 실패 항목 및 수동 조치 방법
- 정적 검증 결과, 불일치 및 검토 범위. 계획 재현 실패 시에도 `unverifiedScopes`에서 실행·파일·스크립트·SQL별 사유와 건수를 확인할 수 있습니다.
- 적용 파일 목록, 복구 정보, 선택 JAA 연계 영향도. Java API의 `result.assessJaa(report, anchors)`로 JAA r9 보고서와 분석 당시의 원문 식별 정보를 대조합니다. [연계 조건](doc/USER-GUIDE.md#jaa-호출-영향도)

변환 계획 비율은 전체 대상 SQL 중 변경 계획에 포함된 비율입니다. `의존 차단 없는 계획 8/10`은 계획 10건 중 8건이 공유 SQL 등의 문제로 차단되지 않았다는 뜻입니다. 실제 적용에는 원본 확인과 쓰기 검사가 필요합니다. 정적 검증 비율에는 변경 없이 검증된 SQL도 포함합니다. 참조 전용 SQL과 추가 매퍼 분기는 따로 표시하며 전체 건수가 미확정이면 비율을 생략합니다. 적용·내보내기 결과는 파일과 구문을 따로 집계합니다. 한 파일에서 일부 SQL만 변경했다면 구문별 `HELD` 건수도 확인하세요. 실제 DB 실행 결과는 별도로 확인하세요.

## 범위 및 제약

JSM은 애플리케이션 SQL 마이그레이션 도구입니다. 데이터 자체의 복제·이관, 운영 DB 배포, ORM 교체, 모든 프로시저 언어의 완전 자동 이식은 지원 대상이 아닙니다. DB 환경에 따라 원본 업무 결과를 완전히 동일하게 유지할 수 없는 SQL도 있으며 이러한 경우는 원인을 보고하고 자동 적용하지 않습니다.

지원되는 일반 SQL과 동적 템플릿도 의미 전제가 부족하거나 대상 DB의 표현 능력이 다르면 원문을 유지합니다. `dialects`와 `explain`으로 기능과 규칙의 제약을 확인할 수 있습니다. 예를 들어 `java -jar jsm.jar e -r query.row-limit`은 행 제한과 동점 행 포함에 필요한 버전 조건을 구분해 보여 줍니다. `java -jar jsm.jar explain --rule query.row-limit --format json`으로 관련 시험 목록(`testIds`)과 공식 문서 링크도 확인할 수 있습니다.

## 빌드 및 배포 파일

GitHub Actions는 Ubuntu/Windows 및 Java 8/11/17/21 실행 호환성을 확인합니다. 전체 CI 성공 후 main 브랜치 Push 또는 정식 버전 Tag에서 단일 배포 Artifact를 생성합니다.

- `java-sql-migration-kit-<version>.jar`
- `SHA256SUMS.txt`

Artifact는 [Actions](https://github.com/UtiliLabs/java-sql-migration-kit/actions), 정식 배포물은 [Releases](https://github.com/UtiliLabs/java-sql-migration-kit/releases)에서 확인합니다. Artifact 보존 기간은 90일입니다. 다운로드 후 Linux/macOS에서는 `sha256sum -c SHA256SUMS.txt`(macOS는 `shasum -a 256 -c SHA256SUMS.txt`), Windows PowerShell에서는 `Get-FileHash .\java-sql-migration-kit-<version>.jar -Algorithm SHA256`으로 checksum을 확인합니다. `<version>`은 실제 제품 버전으로 바꿉니다.

## 보안 및 기여

오류 제보와 기능 제안은 [Issues](https://github.com/UtiliLabs/java-sql-migration-kit/issues)를 이용해 주세요. 개인정보, 인증정보, 회사 소스 또는 실제 업무 쿼리를 공개 이슈에 포함하지 마세요. 보안 취약점은 저장소의 비공개 보안 제보 기능 및 보안 정책을 이용해 주세요.

## 라이선스

Apache License 2.0. 배포물의 LICENSE 및 제3자 고지사항을 확인하세요.

---

<div align="center">

**[UtiliLabs](https://github.com/UtiliLabs)**

*Useful by design. Open by nature.*

</div>
