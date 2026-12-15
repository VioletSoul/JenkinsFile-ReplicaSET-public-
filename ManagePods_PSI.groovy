pipeline {
    agent {
        label 'masterLin'
    }
    tools { oc 'oc-3.11' }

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
        string(name: 'nameUser', defaultValue: '', description: 'Имя пользователя')
        password(name: 'secretUser', defaultValue: '', description: 'Пароль пользователя')
    }

    environment {
        REPLICAS_FILE = 'replicas_all.txt'
    }

    stages {
        stage('Scale PODS') {
            steps {
                wrap([$class: "MaskPasswordsBuildWrapper",
                      varPasswordPairs: [[password: params.nameUser],
                                         [password: params.secretUser]]]) {
                    script {
                        def SYSTEMS = [
                                'S1'         : [url: '...', server: '...:6443', project: '...'],
                        ]

                        currentBuild.displayName = "${params.asName}#${env.BUILD_ID}"

                        def config = SYSTEMS[params.asName]
                        if (!config) {
                            error "Неизвестная система: ${params.asName}"
                        }

                        def url = config.url
                        def server = config.server
                        def project = config.project

                        env.KUBECONFIG = "${env.WORKSPACE}/kubeconfig"

                        echo "Выбрана система: ${params.asName}"
                        echo "Режим dryRun: ${params.dryRun}"
                        echo "Все поды проекта будут переведены в состояние: ${params.asChoice}"
                        echo "URL системы: ${url}"
                        echo "Server API: ${server}"
                        echo "Project: ${project}"

                        sh "oc login -u ${params.nameUser} -p ${params.secretUser} --server=${server} --insecure-skip-tls-verify=true"
                        sleep 5

                        if (!project || project == '__UNDEFINED_PROJECT__') {
                            error "Для системы ${params.asName} не заполнен project в SYSTEMS"
                        }

                        sh "oc project ${project}"
                        sleep 5

                        sh """
                        echo "Текущее значение PATH:"
                        echo \$PATH
                        echo "расположение бинарника oc:"
                        which oc
                        oc version
                        """

                        if (params.asChoice == "0") {
                            sh "touch ${env.REPLICAS_FILE}"

                            if (params.dryRun == "true") {
                                sh """
                                echo "=== DRY-RUN режим выключения ==="
                                echo "Файл реплик: ${env.REPLICAS_FILE}"
                                echo "Секция [${project}] будет перезаписана текущее состояние деплойментов:"
                                oc get deploy -o custom-columns=NAME:.metadata.name,REPLICAS:.spec.replicas --no-headers || true

                                echo "=== DRY-RUN: деплойменты scheduler/timeout будут масштабированы до 0 ==="
                                oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | grep -Ei "scheduler|timeout" || echo "нет таких деплойментов"

                                echo "=== DRY-RUN: остальные деплойменты будут масштабированы до 0 ==="
                                oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | grep -Ev "scheduler|timeout" || echo "нет остальных деплойментов"
                                """
                            } else {
                                sh """
                                echo "=== Проверяем наличие файла ДО удаления секции ==="
                                ls -l ${env.REPLICAS_FILE} || echo "Файл не найден"
                                if grep -q '\\[${project}\\]' ${env.REPLICAS_FILE}; then
                                    echo "Секция для проекта найдена, удаляем..."
                                    awk '/\\[${project}\\]/{flag=1;next}/\\[/{flag=0}flag{next}1' ${env.REPLICAS_FILE} > temp && mv temp ${env.REPLICAS_FILE}
                                else
                                    echo "Секция для проекта не найдена, ничего не удаляем..."
                                fi

                                echo "Добавляем секцию [${project}]"
                                echo '[${project}]' >> ${env.REPLICAS_FILE}
                                oc get deploy -o custom-columns=NAME:.metadata.name,REPLICAS:.spec.replicas --no-headers >> ${env.REPLICAS_FILE}
                                echo "=== Содержимое файла после добавления секции ==="
                                ls -l ${env.REPLICAS_FILE} || echo "Файл не найден"
                                cat ${env.REPLICAS_FILE} || echo "Файл пустой или не найден"
                                echo '' >> ${env.REPLICAS_FILE}

                                echo "=== Останавливаем деплойменты scheduler/timeout ==="
                                for DEPLOY in \$(oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | grep -Ei "scheduler|timeout" || true); do
                                    echo "Скалируем \$DEPLOY до 0"
                                    oc scale deployment/\$DEPLOY --replicas=0
                                done

                                echo "Ждём 60 секунд после остановки scheduler/timeout..."
                                sleep 60

                                echo "=== Останавливаем все остальные деплойменты ==="
                                for DEPLOY in \$(oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | grep -Ev "scheduler|timeout" || true); do
                                    echo "Скалируем \$DEPLOY до 0"
                                    oc scale deployment/\$DEPLOY --replicas=0
                                done
                                """

                                archiveArtifacts artifacts: "${env.REPLICAS_FILE}", fingerprint: true
                            }
                        } else if (params.asChoice == "1") {
                            if (params.dryRun == "true") {
                                sh """
                                echo "=== DRY-RUN режим включения ==="
                                if grep -q '\\[${project}\\]' ${env.REPLICAS_FILE}; then
                                    echo "Секция [${project}] будет использована для восстановления реплик:"
                                    awk '/\\[${project}\\]/{flag=1;next}/\\[/{flag=0}flag' ${env.REPLICAS_FILE}
                                else
                                    echo "Секция [${project}] не найдена, будут подняты все деплойменты с 1 репликой:"
                                    oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | awk '{print \$1, 1}'
                                fi
                                echo "Группы запуска (egress/ingress, dataspace/unimon, прочие, scheduler/timeout) будут отрабатываться в DRY-RUN без scale."
                                """
                            } else {
                                sh """
                                DEPLOY_LIST=""
                                if grep -q '\\[${project}\\]' ${env.REPLICAS_FILE}; then
                                    echo "=== Список деплойментов для запуска ==="
                                    awk '/\\[${project}\\]/{flag=1;next}/\\[/{flag=0}flag' ${env.REPLICAS_FILE}
                                    DEPLOY_LIST=\$(awk '/\\[${project}\\]/{flag=1;next}/\\[/{flag=0}flag' ${env.REPLICAS_FILE})
                                else
                                    echo "Секция [${project}] не найдена в файле ${env.REPLICAS_FILE}!"
                                    echo "Будет произведён запуск всех деплойментов по умолчанию (1 реплика)..."
                                    DEPLOY_LIST=\$(oc get deploy -o custom-columns=NAME:.metadata.name --no-headers | awk '{print \$1, 1}')
                                fi

                                # --- Группа 1: egress/ingress ---
                                GROUP1_DEPLOYS=\$(echo "\$DEPLOY_LIST" | awk '{print \$1, \$2}' | grep -E 'egress|ingress' | grep -Ev 'scheduler|timeout' || true)
                                if [ -n "\$GROUP1_DEPLOYS" ]; then
                                    echo "\$GROUP1_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        echo "Масштабируем \$DEPLOY до \$REPLICAS"
                                        oc scale deployment/\$DEPLOY --replicas=\$REPLICAS &
                                    done
                                    wait
                                    echo "\$GROUP1_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        COUNT=0
                                        while [ \$COUNT -lt 60 ]; do
                                            READY=\$(oc get deployment/\$DEPLOY -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
                                            [ -z "\$READY" ] && READY=0
                                            if [ "\$READY" = "\$REPLICAS" ]; then break; fi
                                            sleep 5
                                            COUNT=\$((COUNT+1))
                                        done
                                        if [ "\$READY" != "\$REPLICAS" ]; then
                                            echo "Deployment \$DEPLOY не стартовал вовремя"
                                            exit 1
                                        fi
                                    done
                                fi

                                # --- Группа 2: dataspace/unimon ---
                                GROUP2_DEPLOYS=\$(echo "\$DEPLOY_LIST" | awk '{print \$1, \$2}' | grep -E 'dataspace|unimon' | grep -Ev 'scheduler|timeout' || true)
                                if [ -n "\$GROUP2_DEPLOYS" ]; then
                                    echo "\$GROUP2_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        echo "Масштабируем \$DEPLOY до \$REPLICAS"
                                        oc scale deployment/\$DEPLOY --replicas=\$REPLICAS &
                                    done
                                    wait
                                    echo "\$GROUP2_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        COUNT=0
                                        while [ \$COUNT -lt 60 ]; do
                                            READY=\$(oc get deployment/\$DEPLOY -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
                                            [ -z "\$READY" ] && READY=0
                                            if [ "\$READY" = "\$REPLICAS" ]; then break; fi
                                            sleep 5
                                            COUNT=\$((COUNT+1))
                                        done
                                        if [ "\$READY" != "\$REPLICAS" ]; then
                                            echo "Deployment \$DEPLOY не стартовал вовремя"
                                            exit 1
                                        fi
                                    done
                                fi

                                # --- Прикладные деплойменты ---
                                OTHER_DEPLOYS=\$(echo "\$DEPLOY_LIST" | awk '{print \$1, \$2}' | grep -Ev 'scheduler|timeout|egress|ingress|dataspace|unimon' || true)
                                if [ -n "\$OTHER_DEPLOYS" ]; then
                                    echo "\$OTHER_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        echo "Масштабируем \$DEPLOY до \$REPLICAS"
                                        oc scale deployment/\$DEPLOY --replicas=\$REPLICAS &
                                    done
                                    wait
                                    echo "\$OTHER_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        COUNT=0
                                        while [ \$COUNT -lt 60 ]; do
                                            READY=\$(oc get deployment/\$DEPLOY -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
                                            [ -z "\$READY" ] && READY=0
                                            if [ "\$READY" = "\$REPLICAS" ]; then break; fi
                                            sleep 5
                                            COUNT=\$((COUNT+1))
                                        done
                                        if [ "\$READY" != "\$REPLICAS" ]; then
                                            echo "Deployment \$DEPLOY не стартовал вовремя"
                                            exit 1
                                        fi
                                    done
                                fi

                                # --- Scheduler/timeout деплойменты ---
                                SCHEDULER_DEPLOYS=\$(echo "\$DEPLOY_LIST" | awk '{print \$1, \$2}' | grep -Ei 'scheduler|timeout' || true)
                                if [ -n "\$SCHEDULER_DEPLOYS" ]; then
                                    echo "\$SCHEDULER_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        echo "Масштабируем \$DEPLOY до \$REPLICAS"
                                        oc scale deployment/\$DEPLOY --replicas=\$REPLICAS &
                                    done
                                    wait
                                    echo "\$SCHEDULER_DEPLOYS" | while read DEPLOY REPLICAS; do
                                        [ -z "\$DEPLOY" ] && continue
                                        [ -z "\$REPLICAS" ] && REPLICAS=1
                                        COUNT=0
                                        while [ \$COUNT -lt 60 ]; do
                                            READY=\$(oc get deployment/\$DEPLOY -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
                                            [ -z "\$READY" ] && READY=0
                                            if [ "\$READY" = "\$REPLICAS" ]; then break; fi
                                            sleep 5
                                            COUNT=\$((COUNT+1))
                                        done
                                        if [ "\$READY" != "\$REPLICAS" ]; then
                                            echo "Scheduler/timeout \$DEPLOY не стартовал вовремя"
                                            exit 1
                                        fi
                                    done
                                fi
                                """
                            }

                        } else {
                            error "Неизвестное значение asChoice: ${params.asChoice}"
                        }
                    }
                }
            }
        }
    }

    post {
        always {
            script {
                if (fileExists(env.REPLICAS_FILE)) {
                    archiveArtifacts artifacts: "${env.REPLICAS_FILE}", onlyIfSuccessful: false
                }
            }
        }
    }
}
