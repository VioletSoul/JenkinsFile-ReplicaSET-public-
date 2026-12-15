pipeline {
    agent any
    parameters {
        choice(name: 'SCENARIO', choices: ['start', 'stop', 'switchover'], description: 'Сценарий: старт/стоп/переключение ролей')
        choice(name: 'STOP_TYPE', choices: ['replica', 'standalone'], description: 'Тип остановки (только для stop)')
        string(name: 'SERVER_NAME', description: 'Полный FQDN сервера (invsvm_ci_svm)')
        string(name: 'DB_NAME', description: 'Имя базы данных (invirpgse_ir_name)')
        string(name: 'CLUSTER_CI', defaultValue: '', description: 'CI кластера (invcluster_ci_cluster, только для switchover)')
    }
    stages {
        stage('Call RLM API') {
            steps {
                script {
                    def scenario = params.SCENARIO
                    def stopType = params.STOP_TYPE
                    def serverName = params.SERVER_NAME
                    def dbName = params.DB_NAME
                    def clusterCi = params.CLUSTER_CI

                    def rlmToken = 'Token {} '
                    def now = new Date().format("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", TimeZone.getTimeZone('UTC'))
                    def serviceType = scenario == "start" ? "pangolin_start" :
                            scenario == "stop" ? "pangolin_stop" :
                                    scenario == "switchover" ? "pangolin_switchover" : ""

                    // Формируем items для каждого сценария
                    def itemsBlock = [:]
                    if (scenario == "switchover") {
                        itemsBlock = [
                                table_id: "pangolincluster",
                                invcluster_ci_cluster: clusterCi
                        ]
                    } else {
                        itemsBlock = [
                                table_id: "pangolinunique",
                                invsvm_ci_svm: serverName,
                                invirpgse_ir_name: dbName
                        ]
                    }

                    def payload = [
                            params: [
                                    skip_sm_conflicts: true
                            ],
                            start_at: "now",
                            service: serviceType,
                            datetime: now,
                            items: [ itemsBlock ]
                    ]

                    // Для start/stop добавляем hosts и action_type/stop
                    if (scenario == "start" || scenario == "stop") {
                        payload.params.hosts = [ [ fqdn: serverName ] ]
                    }
                    if (scenario == "stop") {
                        payload.params.stop = stopType
                        payload.params.action_type = "stop_database"
                    }
                    if (scenario == "start") {
                        payload.params.action_type = "start_database"
                    }

                    def payloadStr = groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(payload))
                    echo "Сформированный JSON payload:"
                    echo payloadStr

                    def curlCmd = """
                    curl -v -X POST "https://{url}/api/tasks.json" \
                    -H "accept: application/json" \
                    -H "Authorization: ${rlmToken}" \
                    -H "Content-Type: application/json" \
                    -d '${payloadStr}'
                    """

                    echo "Команда curl:"
                    echo curlCmd

                    def result = sh(script: curlCmd, returnStdout: true).trim()
                    echo "Ответ от RLM:"
                    echo result
                }
            }
        }
    }
}
