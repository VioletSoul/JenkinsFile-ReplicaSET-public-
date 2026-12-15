pipeline {
    agent {
        label 'masterLin'
    }

    tools {
        oc 'oc-3.11'
    }

    options {
        disableConcurrentBuilds()
        timestamps()
    }

    parameters {
        choice(
                name: 'asName',
                choices: [
                        'S1',
                        ...
                ]
        )

        choice(
                name: 'asChoice',
                choices: ['0', '1'],
                description: '0 - Остановить сервисы, 1 - Включить сервисы'
        )

        choice(
                name: 'dryRun',
                choices: ['false', 'true'],
                description: 'true - только показать действия, без изменений'
        )

        string(
                name: 'nameUser',
                defaultValue: '',
                description: 'Имя пользователя'
        )

        password(
                name: 'secretUser',
                defaultValue: '',
                description: 'Пароль пользователя'
        )

        string(
                name: 'snapshotBuild',
                defaultValue: '',
                description: 'Номер сборки STOP, из которой восстановить реплики (обязателен для START)'
        )
    }

    environment {
        REPLICAS_DIR = 'snapshots'
        START_TIMEOUT = '300'
        STOP_TIMEOUT = '180'
        POLL_INTERVAL = '5'
    }

    stages {

        stage('Initialize') {
            steps {
                script {
                    def SYSTEMS = [
                            'S1': [
                                    server: 'https:...:6443',
                                    project: '...'
                            ],
                            ...
                    ]

                    def config = SYSTEMS[params.asName]

                    if (config == null) {
                        error "Неизвестная система: ${params.asName}"
                    }

                    if (!params.nameUser?.trim() || !params.secretUser) {
                        error 'Не заданы учётные данные OpenShift'
                    }

                    env.AS_NAME = params.asName
                    env.OC_SERVER = config.server
                    env.OC_PROJECT = config.project
                    env.SNAPSHOT_FILE = "${env.REPLICAS_DIR}/${params.asName}.tsv"
                    env.KUBECONFIG = "${env.WORKSPACE}/.kubeconfig-${env.BUILD_TAG}"

                    currentBuild.displayName =
                            "${params.asName}-${params.asChoice == '0' ? 'STOP' : 'START'}#${env.BUILD_NUMBER}"

                    echo "System  : ${env.AS_NAME}"
                    echo "Server  : ${env.OC_SERVER}"
                    echo "Project : ${env.OC_PROJECT}"
                    echo "Action  : ${params.asChoice == '0' ? 'STOP' : 'START'}"
                    echo "Dry-run : ${params.dryRun}"
                }
            }
        }

        stage('OpenShift Login') {
            steps {
                wrap([
                        $class: 'MaskPasswordsBuildWrapper',
                        varPasswordPairs: [
                                [password: params.nameUser],
                                [password: params.secretUser]
                        ]
                ]) {
                    withEnv([
                            "OC_USER=${params.nameUser}",
                            "OC_PASS=${params.secretUser}"
                    ]) {
                        sh '''
                            set -eu

                            oc login \
                                --username="$OC_USER" \
                                --password="$OC_PASS" \
                                --server="$OC_SERVER" \
                                --insecure-skip-tls-verify=true

                            oc get project "$OC_PROJECT" >/dev/null

                            CURRENT_PROJECT="$(oc project -q)"

                            if [ "$CURRENT_PROJECT" != "$OC_PROJECT" ]; then
                                echo "ERROR: OpenShift project mismatch"
                                echo "Expected: $OC_PROJECT"
                                echo "Actual:   $CURRENT_PROJECT"
                                exit 1
                            fi

                            echo "Successfully connected to $OC_PROJECT"
                        '''
                    }
                }
            }
        }

        stage('STOP: Save Snapshot') {
            when {
                expression {
                    params.asChoice == '0'
                }
            }

            steps {
                sh '''
                    set -eu

                    mkdir -p "$REPLICAS_DIR"

                    echo "Collecting Deployments and StatefulSets..."

                    RAW_FILE="$(mktemp)"
                    SNAPSHOT_TMP="$(mktemp)"

                    trap 'rm -f "$RAW_FILE" "$SNAPSHOT_TMP"' EXIT

                    oc get deployment,statefulset \
                        -o=jsonpath='{range .items[*]}{.kind}{"\\t"}{.metadata.name}{"\\t"}{.spec.replicas}{"\\t"}{.metadata.annotations.argocd\\.argoproj\\.io/sync-wave}{"\\n"}{end}' \
                        > "$RAW_FILE"

                    if [ ! -s "$RAW_FILE" ]; then
                        echo "ERROR: No Deployments or StatefulSets found"
                        exit 1
                    fi

                    {
                        echo "#SYSTEM=$AS_NAME"
                        echo "#SERVER=$OC_SERVER"
                        echo "#PROJECT=$OC_PROJECT"
                        echo "#BUILD=$BUILD_NUMBER"
                        echo "#TIMESTAMP=$(date -u '+%Y-%m-%dT%H:%M:%SZ')"

                        awk '
                            NF >= 3 {
                                kind = $1
                                name = $2
                                replicas = $3
                                wave = $4

                                if (replicas !~ /^[0-9]+$/) {
                                    print "ERROR: Invalid replica count for " name > "/dev/stderr"
                                    exit 1
                                }

                                if (wave == "" || wave !~ /^-?[0-9]+$/) {
                                    wave = 3
                                }

                                print kind "\\t" name "\\t" replicas "\\t" wave
                            }
                        ' "$RAW_FILE"
                    } > "$SNAPSHOT_TMP"

                    if ! grep -qE '^(Deployment|StatefulSet)[[:space:]]' "$SNAPSHOT_TMP"; then
                        echo "ERROR: Snapshot contains no valid workload entries"
                        exit 1
                    fi

                    mv "$SNAPSHOT_TMP" "$SNAPSHOT_FILE"

                    echo "Snapshot created:"
                    cat "$SNAPSHOT_FILE"
                '''

                script {
                    if (params.dryRun == 'true') {
                        echo 'DRY-RUN: snapshot was inspected but will not be archived or used to change workloads.'
                    } else {
                        archiveArtifacts(
                                artifacts: env.SNAPSHOT_FILE,
                                fingerprint: true,
                                onlyIfSuccessful: true
                        )
                    }
                }
            }
        }

        stage('STOP: Scale Down') {
            when {
                expression {
                    params.asChoice == '0'
                }
            }

            steps {
                script {
                    if (params.dryRun == 'true') {
                        sh '''
                            set -eu

                            echo "=== DRY-RUN STOP ==="
                            echo "No scale commands will be executed."
                            echo "Current workloads:"

                            oc get deployment,statefulset \
                                -o custom-columns=KIND:.kind,NAME:.metadata.name,REPLICAS:.spec.replicas \
                                --no-headers
                        '''
                    } else {
                        sh '''
                            set -eu

                            ORDER_FILE="$(mktemp)"
                            trap 'rm -f "$ORDER_FILE"' EXIT

                            awk -F '\\t' '
                                !/^#/ && NF >= 4 {
                                    control = ($2 ~ /(scheduler|timeout)/) ? 0 : 1
                                    dependency = 2

                                    if ($2 == "synapse-metrics-agent") {
                                        dependency = 0
                                    } else if ($2 == "synapse-metrics-adapter") {
                                        dependency = 1
                                    }

                                    print control "\\t" $4 "\\t" dependency "\\t" $1 "\\t" $2 "\\t" $3
                                }
                            ' "$SNAPSHOT_FILE" |
                                sort -k1,1n -k2,2nr -k3,3nr > "$ORDER_FILE"

                            while IFS="$(printf '\\t')" read -r PHASE WAVE RANK KIND NAME REPLICAS; do
                                [ -n "$NAME" ] || continue

                                RESOURCE="$KIND/$NAME"

                                echo "Stopping $RESOURCE (SyncWave=$WAVE)"

                                oc scale "$RESOURCE" --replicas=0

                                COUNT=0

                                while [ "$COUNT" -lt "$STOP_TIMEOUT" ]; do
                                    STATUS="$(oc get "$RESOURCE" \
                                        -o=jsonpath='{.spec.replicas}{" "}{.status.replicas}' \
                                        2>/dev/null)" || {
                                            echo "ERROR: Cannot read status of $RESOURCE"
                                            exit 1
                                        }

                                    set -- $STATUS
                                    DESIRED="${1:-0}"
                                    ACTUAL="${2:-0}"

                                    [ -n "$ACTUAL" ] || ACTUAL=0

                                    if [ "$DESIRED" = "0" ] && [ "$ACTUAL" = "0" ]; then
                                        break
                                    fi

                                    sleep "$POLL_INTERVAL"
                                    COUNT=$((COUNT + POLL_INTERVAL))
                                done

                                if [ "$ACTUAL" != "0" ]; then
                                    echo "ERROR: Timeout waiting for $RESOURCE to scale down"
                                    exit 1
                                fi

                            done < "$ORDER_FILE"

                            echo "All workloads have been scaled down."
                        '''
                    }
                }
            }
        }

        stage('START: Retrieve Snapshot') {
            when {
                expression {
                    params.asChoice == '1'
                }
            }

            steps {
                script {
                    if (!params.snapshotBuild?.trim()) {
                        error 'Для START необходимо указать номер сборки STOP в параметре snapshotBuild'
                    }

                    sh 'mkdir -p restore'

                    copyArtifacts(
                            projectName: env.JOB_NAME,
                            selector: specific(params.snapshotBuild.trim()),
                            filter: "snapshots/${params.asName}.tsv",
                            target: 'restore',
                            flatten: true
                    )

                    env.RESTORE_FILE = "restore/${params.asName}.tsv"

                    if (!fileExists(env.RESTORE_FILE)) {
                        error "Snapshot not found: ${env.RESTORE_FILE}"
                    }

                    sh '''
                        set -eu

                        FILE="$RESTORE_FILE"

                        grep -Fx "#SYSTEM=$AS_NAME" "$FILE" >/dev/null || {
                            echo "ERROR: Snapshot system mismatch"
                            exit 1
                        }

                        grep -Fx "#SERVER=$OC_SERVER" "$FILE" >/dev/null || {
                            echo "ERROR: Snapshot OpenShift server mismatch"
                            exit 1
                        }

                        grep -Fx "#PROJECT=$OC_PROJECT" "$FILE" >/dev/null || {
                            echo "ERROR: Snapshot project mismatch"
                            exit 1
                        }

                        if ! grep -qE '^(Deployment|StatefulSet)[[:space:]]' "$FILE"; then
                            echo "ERROR: Snapshot contains no workload entries"
                            exit 1
                        fi

                        echo "Snapshot successfully validated."
                        cat "$FILE"
                    '''
                }
            }
        }

        stage('START: Validate Workloads') {
            when {
                expression {
                    params.asChoice == '1'
                }
            }

            steps {
                sh '''
                    set -eu

                    CURRENT="$(mktemp)"
                    SAVED="$(mktemp)"
                    EXTRA="$(mktemp)"
                    MISSING="$(mktemp)"

                    trap 'rm -f "$CURRENT" "$SAVED" "$EXTRA" "$MISSING"' EXIT

                    oc get deployment,statefulset \
                        -o custom-columns=KIND:.kind,NAME:.metadata.name \
                        --no-headers |
                        awk '{print $1 "\\t" $2}' |
                        sort > "$CURRENT"

                    awk -F '\\t' '
                        !/^#/ && NF >= 4 {
                            print $1 "\\t" $2
                        }
                    ' "$RESTORE_FILE" |
                        sort > "$SAVED"

                    comm -23 "$CURRENT" "$SAVED" > "$EXTRA"
                    comm -13 "$CURRENT" "$SAVED" > "$MISSING"

                    if [ -s "$EXTRA" ]; then
                        echo "ERROR: New workloads are not present in the snapshot:"
                        cat "$EXTRA"
                        exit 1
                    fi

                    if [ -s "$MISSING" ]; then
                        echo "ERROR: Snapshot contains workloads that no longer exist:"
                        cat "$MISSING"
                        exit 1
                    fi

                    echo "Workload inventory matches the snapshot."
                '''
            }
        }

        stage('START: Scale Up') {
            when {
                expression {
                    params.asChoice == '1'
                }
            }

            steps {
                script {
                    if (params.dryRun == 'true') {
                        sh '''
                            set -eu

                            echo "=== DRY-RUN START ==="
                            echo "No scale commands will be executed."
                            echo "Planned startup order:"

                            awk -F '\\t' '
                                !/^#/ && NF >= 4 {
                                    control = ($2 ~ /(scheduler|timeout)/) ? 1 : 0
                                    dependency = 2

                                    if ($2 == "synapse-metrics-adapter") {
                                        dependency = 0
                                    } else if ($2 == "synapse-metrics-agent") {
                                        dependency = 1
                                    }

                                    print control "\\t" $4 "\\t" dependency "\\t" $1 "\\t" $2 "\\t" $3
                                }
                            ' "$RESTORE_FILE" |
                                sort -k1,1n -k2,2n -k3,3n
                        '''
                    } else {
                        sh '''
                            set -eu

                            ORDER_FILE="$(mktemp)"
                            trap 'rm -f "$ORDER_FILE"' EXIT

                            awk -F '\\t' '
                                !/^#/ && NF >= 4 {
                                    control = ($2 ~ /(scheduler|timeout)/) ? 1 : 0
                                    dependency = 2

                                    if ($2 == "synapse-metrics-adapter") {
                                        dependency = 0
                                    } else if ($2 == "synapse-metrics-agent") {
                                        dependency = 1
                                    }

                                    print control "\\t" $4 "\\t" dependency "\\t" $1 "\\t" $2 "\\t" $3
                                }
                            ' "$RESTORE_FILE" |
                                sort -k1,1n -k2,2n -k3,3n > "$ORDER_FILE"

                            while IFS="$(printf '\\t')" read -r PHASE WAVE RANK KIND NAME REPLICAS; do
                                [ -n "$NAME" ] || continue

                                RESOURCE="$KIND/$NAME"

                                echo "Starting $RESOURCE"
                                echo "SyncWave=$WAVE, replicas=$REPLICAS"

                                oc scale "$RESOURCE" --replicas="$REPLICAS"

                                COUNT=0
                                READY=0

                                while [ "$COUNT" -lt "$START_TIMEOUT" ]; do
                                    STATUS="$(oc get "$RESOURCE" \
                                        -o=jsonpath='{.spec.replicas}{" "}{.status.readyReplicas}{" "}{.status.observedGeneration}{" "}{.metadata.generation}' \
                                        2>/dev/null)" || {
                                            echo "ERROR: Cannot read status of $RESOURCE"
                                            exit 1
                                        }

                                    set -- $STATUS

                                    DESIRED="${1:-0}"
                                    READY="${2:-0}"
                                    OBSERVED="${3:-0}"
                                    GENERATION="${4:-0}"

                                    [ -n "$READY" ] || READY=0

                                    if [ "$DESIRED" = "$REPLICAS" ] &&
                                       [ "$READY" = "$REPLICAS" ] &&
                                       [ "$OBSERVED" -ge "$GENERATION" ]; then
                                        break
                                    fi

                                    sleep "$POLL_INTERVAL"
                                    COUNT=$((COUNT + POLL_INTERVAL))
                                done

                                if [ "$READY" != "$REPLICAS" ]; then
                                    echo "ERROR: $RESOURCE did not become ready"
                                    echo "Expected replicas: $REPLICAS"
                                    echo "Ready replicas:    $READY"
                                    exit 1
                                fi

                                echo "$RESOURCE is ready."
                            done < "$ORDER_FILE"

                            echo "All workloads have been restored."
                        '''
                    }
                }
            }
        }
    }

    post {
        always {
            script {
                sh '''
                    rm -f "$KUBECONFIG" 2>/dev/null || true
                '''

                echo "Pipeline finished: ${currentBuild.currentResult}"
            }
        }
    }
}